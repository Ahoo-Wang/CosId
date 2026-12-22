/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.cosid.migration;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

import me.ahoo.cosid.migration.source.RedisSource;
import me.ahoo.cosid.migration.target.RedisTarget;

import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.cluster.api.StatefulRedisClusterConnection;
import io.lettuce.core.cluster.api.sync.RedisClusterCommands;
import io.lettuce.core.cluster.models.partitions.Partitions;
import io.lettuce.core.cluster.models.partitions.RedisClusterNode;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

class RedisConnectionTest {
    @Test
    void globEscapeMatchesTheLiteralOnly() {
        assertThat(RedisConnection.globEscape("app.order"), is("app.order"));
        assertThat(RedisConnection.globEscape("a*b?c[d]e\\f"), is("a\\*b\\?c\\[d\\]e\\\\f"));
    }

    @Test
    void aWriteWaitsForAReplicaWhenTheNodeHasOne() {
        // R1-mig-02.
        assertThat(RedisConnection.connectedReplicas("# Replication\r\nrole:master\r\nconnected_slaves:2\r\n"), is(2));
        assertThat(RedisConnection.connectedReplicas("# Replication\r\nrole:master\r\n"), is(0));
        List<String> calls = new ArrayList<>();
        assertThat(replicated(calls, "connected_slaves:0", 0L), is(true));
        assertThat(calls, is(List.of("info")));
        calls.clear();
        assertThat(replicated(calls, "connected_slaves:1", 1L), is(true));
        assertThat(calls, is(List.of("info", "waitForReplication 1 5000")));
        IllegalStateException lost = assertThrows(IllegalStateException.class, () -> replicated(new ArrayList<>(), "connected_slaves:1", 0L));
        assertThat(lost.getMessage(), containsString("The write of [k] reached no replica within PT5S"));
        assertThat(lost.getMessage(), containsString("run the step again: it writes again"));
    }

    @Test
    void aWriteOnAClosedConnectionFailsAndNoListenerStaysBehind() {
        // A cluster node connection that is closed hands what is pending to another one, maybe before it tells of the disconnect.
        List<String> listeners = new ArrayList<>();
        assertThat(replicated(new ArrayList<>(), "connected_slaves:1", 1L, true, listeners), is(true));
        assertThat(listeners, is(List.of("addListener", "removeListener")));
        listeners.clear();
        IllegalStateException lost = assertThrows(IllegalStateException.class,
            () -> replicated(new ArrayList<>(), "connected_slaves:1", 1L, false, listeners));
        assertThat(lost.getMessage(), containsString("The connection to Redis was lost during the write of [k]"));
        assertThat("after a failure too", listeners, is(List.of("addListener", "removeListener")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aClusterWritesOnTheConnectionItWaitsOn() {
        // R2-mig-03: WAIT counts the writes of its own connection; in a cluster the seal, the raise and the slots go over
        // the connection to the primary of the key's slot, the one WAIT runs on, not over the routing connection.
        List<String> calls = new ArrayList<>();
        RedisCommands<String, String> node = (RedisCommands<String, String>) Proxy.newProxyInstance(RedisCommands.class.getClassLoader(),
            new Class<?>[]{RedisCommands.class}, (proxy, method, args) -> {
                calls.add(method.getName());
                return switch (method.getName()) {
                    case "info" -> "connected_slaves:1";
                    case "waitForReplication" -> 1L;
                    case "get" -> "100";
                    case "incrby" -> 100L + (Long) args[1];
                    case "eval" -> List.of(42L, 0L);
                    default -> throw new UnsupportedOperationException(method.getName());
                };
            });
        RedisClusterCommands<String, String> routing = (RedisClusterCommands<String, String>) Proxy.newProxyInstance(
            RedisClusterCommands.class.getClassLoader(), new Class<?>[]{RedisClusterCommands.class}, (proxy, method, args) -> {
                throw new AssertionError("the routing connection was used for " + method.getName());
            });
        try (RedisTarget target = new RedisTarget(new RedisConnection(() -> { }, () -> { }, routing, true, key -> connection(node)))) {
            assertThat(target.raise("app/order", 42).next(), is(42L));
        }
        assertThat(calls, is(List.of("eval", "info", "waitForReplication")));
        calls.clear();
        try (RedisSource source = new RedisSource(new RedisConnection(() -> { }, () -> { }, routing, true, key -> connection(node)))) {
            assertThat(source.seal("app", "order", 1000), is(1100L));
        }
        assertThat(calls, is(List.of("get", "incrby", "info", "waitForReplication")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aClusterWriteResolvesItsNodeOnceAndRejectsMissingPartition() {
        // MIG-02: write and WAIT use the exact same resolved node connection, and an unmapped slot fails clearly.
        List<String> calls = new ArrayList<>();
        RedisCommands<String, String> node = (RedisCommands<String, String>) Proxy.newProxyInstance(RedisCommands.class.getClassLoader(),
            new Class<?>[]{RedisCommands.class}, (proxy, method, args) -> {
                calls.add(method.getName());
                return switch (method.getName()) {
                    case "info" -> "connected_slaves:1";
                    case "waitForReplication" -> 1L;
                    case "get" -> "100";
                    case "incrby" -> 100L + (Long) args[1];
                    case "eval" -> List.of(42L, 0L);
                    default -> throw new UnsupportedOperationException(method.getName());
                };
            });
        RedisClusterCommands<String, String> routing = (RedisClusterCommands<String, String>) Proxy.newProxyInstance(
            RedisClusterCommands.class.getClassLoader(), new Class<?>[]{RedisClusterCommands.class}, (proxy, method, args) -> {
                throw new AssertionError("the routing connection was used for " + method.getName());
            });
        AtomicInteger lookups = new AtomicInteger();
        try (RedisTarget target = new RedisTarget(new RedisConnection(() -> { }, () -> { }, routing, true, key -> {
            lookups.incrementAndGet();
            return connection(node);
        }))) {
            assertThat(target.raise("app/order", 42).next(), is(42L));
        }
        assertThat("write and WAIT share one lookup", lookups.get(), is(1));
        assertThat(calls, is(List.of("eval", "info", "waitForReplication")));

        StatefulRedisClusterConnection<String, String> emptyCluster = (StatefulRedisClusterConnection<String, String>) Proxy.newProxyInstance(
            StatefulRedisClusterConnection.class.getClassLoader(), new Class<?>[]{StatefulRedisClusterConnection.class}, (proxy, method, args) -> {
                if ("getPartitions".equals(method.getName())) {
                    return new Partitions();
                }
                throw new UnsupportedOperationException(method.getName());
            });
        IllegalStateException unmapped = assertThrows(IllegalStateException.class,
            () -> RedisConnection.clusterNode(emptyCluster, "cosid:{app}:slot"));
        assertThat(unmapped.getMessage(), containsString("No Redis Cluster node serves the key"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void clusterNodeResolvesSlotOwnerAndCloseSwallowsErrors() {
        Partitions partitions = new Partitions();
        partitions.reload(List.of(new RedisClusterNode(RedisURI.create("127.0.0.1", 7000), "node-1", true, null, 0, 0, 0,
            IntStream.range(0, 16384).boxed().toList(), EnumSet.of(RedisClusterNode.NodeFlag.UPSTREAM))));
        RedisCommands<String, String> sync = (RedisCommands<String, String>) Proxy.newProxyInstance(RedisCommands.class.getClassLoader(),
            new Class<?>[]{RedisCommands.class}, (proxy, method, args) -> null);
        StatefulRedisConnection<String, String> nodeConnection = connection(sync);
        StatefulRedisClusterConnection<String, String> cluster = (StatefulRedisClusterConnection<String, String>) Proxy.newProxyInstance(
            StatefulRedisClusterConnection.class.getClassLoader(), new Class<?>[]{StatefulRedisClusterConnection.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getPartitions" -> partitions;
                case "getConnection" -> "node-1".equals(args[0]) ? nodeConnection : null;
                default -> throw new UnsupportedOperationException(method.getName());
            });
        assertThat(RedisConnection.clusterNode(cluster, "cosid:{app}:slot"), sameInstance(nodeConnection));

        AtomicInteger closed = new AtomicInteger();
        RedisConnection connection = new RedisConnection(() -> {
            closed.incrementAndGet();
            throw new IllegalStateException("client close error");
        }, () -> {
            closed.incrementAndGet();
            throw new IllegalStateException("connection close error");
        }, sync, true, key -> nodeConnection);
        assertThat(connection.commands(), sameInstance(sync));
        assertThat(connection.cluster(), is(true));
        connection.close();
        assertThat("both connection and client close run even when throwing", closed.get(), is(2));
    }

    private static boolean replicated(List<String> calls, String info, long acknowledged) {
        return replicated(calls, info, acknowledged, true, new ArrayList<>());
    }

    @SuppressWarnings("unchecked")
    private static boolean replicated(List<String> calls, String info, long acknowledged, boolean open, List<String> listeners) {
        RedisCommands<String, String> node = (RedisCommands<String, String>) Proxy.newProxyInstance(RedisCommands.class.getClassLoader(),
            new Class<?>[]{RedisCommands.class}, (proxy, method, args) -> switch (method.getName()) {
                case "info" -> {
                    calls.add("info");
                    yield info;
                }
                case "waitForReplication" -> {
                    calls.add("waitForReplication " + args[0] + " " + args[1]);
                    yield acknowledged;
                }
                default -> throw new UnsupportedOperationException(method.getName());
            });
        try (RedisConnection redis = new RedisConnection(() -> { }, () -> { }, null, false, key -> connection(node, open, listeners))) {
            return redis.replicated("k", "it writes again", commands -> true);
        }
    }

    /** An open connection that runs {@code commands} and never drops (ReplicatedWriteTest has one that does). */
    private static StatefulRedisConnection<String, String> connection(RedisCommands<String, String> commands) {
        return connection(commands, true, new ArrayList<>());
    }

    /** {@code listeners} gets the name of each method that adds or removes one. */
    @SuppressWarnings("unchecked")
    private static StatefulRedisConnection<String, String> connection(RedisCommands<String, String> commands, boolean open,
                                                                      List<String> listeners) {
        return (StatefulRedisConnection<String, String>) Proxy.newProxyInstance(StatefulRedisConnection.class.getClassLoader(),
            new Class<?>[]{StatefulRedisConnection.class}, (proxy, method, args) -> switch (method.getName()) {
                case "sync" -> commands;
                case "isOpen" -> open;
                case "addListener", "removeListener" -> {
                    listeners.add(method.getName());
                    yield null;
                }
                default -> throw new UnsupportedOperationException(method.getName());
            });
    }
}
