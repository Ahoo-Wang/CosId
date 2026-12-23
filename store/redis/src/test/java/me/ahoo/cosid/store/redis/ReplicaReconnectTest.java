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

package me.ahoo.cosid.store.redis;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import me.ahoo.cosid.segment.Range;
import me.ahoo.cosid.store.Store;

import io.lettuce.core.KillArgs;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.internal.HostAndPort;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DnsResolvers;
import io.lettuce.core.resource.MappingSocketAddressResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link WaitReplayTest} on real servers: the connection of a store drops while its {@code WAIT} is pending, on the same
 * primary and in a failover. Each step waits for the state it needs, so nothing depends on timing.
 */
class ReplicaReconnectTest {
    private static final String KEY = "ns/order";
    /** Twice the {@code WAIT} timeout bounds a call; a test that hangs ends here. */
    private static final long LIMIT_SECONDS = 3 * RedisServers.TIMEOUT.toSeconds();
    /** A client blocked in {@code WAIT}, by {@code CLIENT LIST}: an idle one whose last command it was has no flag {@code b}. */
    private static final Pattern VERSION = Pattern.compile("redis_version:(\\d+)\\.(\\d+)");
    private static final Pattern WAITING = Pattern.compile("(?m)^id=(\\d+) .*\\bflags=\\w*b\\w* .*\\bcmd=wait\\b");

    private final RedisServers.Replicated pair = RedisServers.replicated();
    private final ExecutorService caller = Executors.newSingleThreadExecutor();

    @AfterEach
    void stop() {
        caller.shutdownNow();
        pair.stop();
    }

    private static Range reserve(Store store) {
        return store.ranges().reserve(KEY, 10, 0);
    }

    /** Cuts the connection whose {@code WAIT} is pending on the primary, as soon as one is. */
    private void cutAtWait() throws InterruptedException {
        long deadline = System.nanoTime() + RedisServers.TIMEOUT.toNanos();
        try (StatefulRedisConnection<String, String> admin = pair.primary().connect()) {
            while (true) {
                String clients = admin.sync().clientList();
                Matcher waiting = WAITING.matcher(clients);
                if (waiting.find()) {
                    assertEquals(1L, admin.sync().clientKill(KillArgs.Builder.id(Long.parseLong(waiting.group(1)))));
                    return;
                }
                if (System.nanoTime() > deadline) {
                    throw new AssertionError("No WAIT is pending on the primary: " + clients);
                }
                Thread.sleep(20);
            }
        }
    }

    private static void assertLost(Future<Range> reserved) {
        ExecutionException failure = assertThrows(ExecutionException.class, () -> reserved.get(LIMIT_SECONDS, TimeUnit.SECONDS));
        RedisStoreException lost = assertInstanceOf(RedisStoreException.class, failure.getCause());
        assertThat(lost.getMessage(), containsString("The connection to Redis was lost before WAIT 1 confirmed the write"));
    }

    /** Runs {@code step} while the replica is connected but acknowledges nothing. */
    private void whileTheReplicaIsPaused(Step step) throws Exception {
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(pair.replicaContainer().getContainerId()).exec();
        try {
            step.run();
        } finally {
            docker.unpauseContainerCmd(pair.replicaContainer().getContainerId()).exec();
        }
    }

    @FunctionalInterface
    private interface Step {
        void run() throws Exception;
    }

    // What Lettuce and the server make of a WAIT whose connection drops, without the store: why its answer cannot count. From 7.2 on
    // WAIT looks at the offset of the last write of its connection. The new connection has none, so the server answers at once that a
    // replica has the write, which is wrong. Before 7.2 every command sets that offset, the handshake of the new connection too, so
    // WAIT goes on waiting for the write and times out. (c->woff: call() in server.c from 7.2 on, processCommand() before.)
    @Test
    void theAnswerToAReplayedWaitDependsOnTheVersion() throws Exception {
        try (StatefulRedisConnection<String, String> connection = pair.primary().connect()) {
            Matcher version = VERSION.matcher(connection.sync().info("server"));
            assertTrue(version.find());
            boolean ofTheLastWrite = Integer.parseInt(version.group(1)) * 100 + Integer.parseInt(version.group(2)) >= 702;
            whileTheReplicaIsPaused(() -> {
                connection.sync().set("unreplicated", "1");
                assertThat("the replica is online", connection.sync().info("replication"), containsString("state=online"));
                RedisFuture<Long> replayed = connection.async().waitForReplication(1, RedisServers.TIMEOUT.toMillis());
                cutAtWait();
                long cut = System.nanoTime();
                long replicas = replayed.get(LIMIT_SECONDS, TimeUnit.SECONDS);
                Duration took = Duration.ofNanos(System.nanoTime() - cut);
                String answer = version.group() + " answered " + replicas + " after " + took;
                assertEquals(ofTheLastWrite ? 1 : 0, replicas, answer);
                assertEquals(ofTheLastWrite, took.compareTo(RedisServers.TIMEOUT.dividedBy(2)) < 0, answer);
            });
        }
    }

    @Test
    void aWaitReplayedOnTheSamePrimaryDoesNotAcknowledge() throws Exception {
        try (Store store = RedisServers.open(pair.primary(), Map.of())) {
            assertEquals(new Range(0, 10), reserve(store));
            whileTheReplicaIsPaused(() -> {
                Future<Range> reserved = caller.submit(() -> reserve(store));
                cutAtWait();
                assertLost(reserved);
            });
            assertEquals(new Range(20, 30), reserve(store), "the lost range is a gap");
        }
    }

    // The replica was promoted, and the address moves to it while the old primary, which nobody told yet, still takes a write.
    // The old primary comes back as a replica of the new one, which can then answer WAIT 1.
    @Test
    void aRangeLostInAFailoverIsNotHandedOutTwice() throws Exception {
        AtomicReference<GenericContainer<?>> serving = new AtomicReference<>(pair.primaryContainer());
        ClientResources resources = ClientResources.builder()
            .socketAddressResolver(MappingSocketAddressResolver.create(DnsResolvers.UNRESOLVED,
                address -> HostAndPort.of(serving.get().getHost(), serving.get().getMappedPort(6379))))
            .build();
        RedisClient client = RedisClient.create(resources, RedisURI.create("redis://redis:6379"));
        try (Store store = RedisServers.open(client, Map.of());
             StatefulRedisConnection<String, String> oldPrimary = pair.primary().connect();
             StatefulRedisConnection<String, String> newPrimary = pair.replica().connect()) {
            assertEquals(new Range(0, 10), reserve(store));
            newPrimary.sync().replicaofNoOne();
            newPrimary.sync().configSet("repl-diskless-sync-delay", "0");

            Future<Range> reserved = caller.submit(() -> reserve(store));
            serving.set(pair.replicaContainer());
            cutAtWait();
            oldPrimary.sync().replicaof("replica", 6379);
            assertLost(reserved);

            assertEquals(new Range(10, 20), reserve(store), "the new primary never had the write, so it gives this range: nobody else may have it");
        } finally {
            client.shutdown();
            resources.shutdown();
        }
    }
}
