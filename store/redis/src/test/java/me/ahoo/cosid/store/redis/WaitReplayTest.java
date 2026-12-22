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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import me.ahoo.cosid.lease.AcquireReason;
import me.ahoo.cosid.lease.AcquireResult;
import me.ahoo.cosid.lease.Owner;
import me.ahoo.cosid.segment.Range;
import me.ahoo.cosid.store.Store;
import me.ahoo.cosid.store.StoreConfig;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.failover.MultiDbClient;
import io.lettuce.core.failover.api.DatabaseConfig;
import io.lettuce.core.failover.health.HealthCheckStrategySupplier;
import io.lettuce.core.masterreplica.StatefulRedisMasterReplicaConnection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * A connection that drops while {@code WAIT} is pending: Lettuce replays it on the next connection, which wrote nothing,
 * and gets an answer that says nothing about the write. It must never count as an acknowledgement. No Docker: the server
 * is a {@link FakeRedis}, which cuts the connection at the {@code WAIT}.
 */
class WaitReplayTest {
    /** Long, so that only a wrong answer ends a call early: the client reconnects within it on a slow machine too. */
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String KEY = "ns/order";
    /** The answer a replayed {@code WAIT} gets. */
    private static final FakeRedis.Wait REPLAYED = new FakeRedis.Wait(false, 1);
    private static final FakeRedis.Wait ACKNOWLEDGED = new FakeRedis.Wait(true, 1);

    private final FakeRedis redis = new FakeRedis();

    @AfterEach
    void close() {
        redis.close();
    }

    private static Store open(FakeRedis redis, boolean cluster) {
        return new RedisStoreProvider().open(StoreConfig.builder("redis", RedisStoreProvider.TYPE)
            .timeout(TIMEOUT)
            .option("uri", redis.uri())
            .option("cluster", cluster)
            .option("wait", 1)
            .build());
    }

    private static void assertLost(Executable call) {
        RedisStoreException lost = assertThrows(RedisStoreException.class, call);
        assertThat(lost.getMessage(), containsString("The connection to Redis was lost before WAIT 1 confirmed the write"));
    }

    @Test
    void aReplayedWaitDoesNotAcknowledgeAReserve() {
        try (Store store = open(redis, false)) {
            assertEquals(new Range(0, 10), store.ranges().reserve(KEY, 10, 0));
            redis.replicate(false);
            redis.cutAtWait(() -> {
            });
            assertLost(() -> store.ranges().reserve(KEY, 10, 0));
            assertEquals(List.of(ACKNOWLEDGED, REPLAYED), redis.waits(), "the server did answer the replay");
            redis.replicate(true);
            assertEquals(new Range(20, 30), store.ranges().reserve(KEY, 10, 0), "the lost range is a gap");
        }
    }

    // Something in between dropped the idle connection, and the client notices when it sends the script. It sends it again on
    // the next connection, where WAIT follows and covers it. A drop after that counts as ever.
    @Test
    void aScriptSentAgainIsCoveredByItsWait() {
        try (Store store = open(redis, false)) {
            assertEquals(new Range(0, 10), store.ranges().reserve(KEY, 10, 0));
            redis.cutAtScript();
            assertEquals(new Range(10, 20), store.ranges().reserve(KEY, 10, 0));
            assertEquals(List.of(ACKNOWLEDGED, ACKNOWLEDGED), redis.waits());
            redis.replicate(false);
            redis.cutAtScript();
            redis.cutAtWait(() -> {
            });
            assertLost(() -> store.ranges().reserve(KEY, 10, 0));
            assertEquals(List.of(ACKNOWLEDGED, ACKNOWLEDGED, REPLAYED), redis.waits());
        }
    }

    // The calling thread was slow: the reply came, and the connection dropped after it, before it could look at either.
    @Test
    @SuppressWarnings("unchecked")
    void aDropRightAfterTheReplyCounts() {
        redis.replicate(false);
        RedisClient client = RedisClient.create(redis.uri());
        try (StatefulRedisConnection<String, String> connection = client.connect()) {
            RedisAsyncCommands<String, String> commands = connection.async();
            RedisAsyncCommands<String, String> slow = (RedisAsyncCommands<String, String>) Proxy.newProxyInstance(WaitReplayTest.class.getClassLoader(),
                new Class<?>[] {RedisAsyncCommands.class}, (proxy, method, args) -> {
                    Object result = method.invoke(commands, args);
                    if ("eval".equals(method.getName())) {
                        assertTrue(((RedisFuture<?>) result).await(10, TimeUnit.SECONDS));
                        redis.hold();
                        redis.cut();
                        redis.awaitClient();
                        redis.release();
                    }
                    return result;
                });
            RedisScripts scripts = LettuceRedisScripts.of(intercepted(connection, method -> "async".equals(method) ? slow : null), TIMEOUT, 1);
            assertLost(() -> new RedisStore(scripts).reserve(KEY, 10, 0));
            assertEquals(List.of(REPLAYED), redis.waits());
        } finally {
            client.shutdown();
        }
    }

    // The first call of a server: EVALSHA answers NOSCRIPT, and EVAL runs the script.
    @Test
    void aReplayedWaitDoesNotAcknowledgeAScriptRunByText() {
        try (Store store = open(redis, false)) {
            redis.replicate(false);
            redis.cutAtWait(() -> {
            });
            assertLost(() -> store.ranges().reserve(KEY, 10, 0));
            assertEquals(List.of(REPLAYED), redis.waits());
        }
    }

    @Test
    void noRangeIsHandedOutTwiceAfterAFailover() {
        List<Range> issued = new ArrayList<>();
        try (Store store = open(redis, false)) {
            issued.add(store.ranges().reserve(KEY, 10, 0));
            redis.replicate(false);
            redis.cutAtWait(redis::failOver);
            for (int call = 0; call < 2; call++) {
                try {
                    issued.add(store.ranges().reserve(KEY, 10, 0));
                } catch (RedisStoreException unknown) {
                    // no range, so no id
                }
            }
        }
        // The new primary never had the range of the lost call and reserves it again: one caller got it, not two.
        assertEquals(List.of(new Range(0, 10), new Range(10, 20)), issued);
    }

    @Test
    void aReplayedWaitDoesNotAcknowledgeAnAcquireAndARetryDoes() {
        Owner owner = new Owner("host", UUID.randomUUID());
        try (Store store = open(redis, false)) {
            redis.replicate(false);
            redis.cutAtWait(() -> {
            });
            assertLost(() -> acquire(store, owner));
            redis.replicate(true);
            AcquireResult.Acquired retried = assertInstanceOf(AcquireResult.Acquired.class, acquire(store, owner));
            assertEquals(AcquireReason.IDEMPOTENT, retried.reason());
            assertEquals(List.of(REPLAYED, ACKNOWLEDGED), redis.waits(), "the retry wrote the row again, so its WAIT covers it");
        }
    }

    private static AcquireResult acquire(Store store, Owner owner) {
        return store.slots().acquire("ns", owner, 4, Duration.ofSeconds(30), Duration.ofSeconds(1), 0, OptionalInt.empty());
    }

    @Test
    void aReplayedWaitOfAClusterNodeDoesNotAcknowledge() {
        FakeRedis.cluster(redis);
        try (Store store = open(redis, true)) {
            assertEquals(new Range(0, 10), store.ranges().reserve(KEY, 10, 0));
            redis.replicate(false);
            redis.cutAtWait(() -> {
            });
            assertLost(() -> store.ranges().reserve(KEY, 10, 0));
            assertEquals(List.of(ACKNOWLEDGED, REPLAYED), redis.waits());
        }
    }

    // The connection that counts is the one of the node that ran the script, not of the one that answered MOVED.
    @Test
    void aReplayedWaitOfTheNodeARedirectNamesDoesNotAcknowledge() {
        try (FakeRedis target = new FakeRedis()) {
            FakeRedis.cluster(redis, target);
            try (Store store = open(redis, true)) {
                redis.moveTo(target);
                assertEquals(new Range(0, 10), store.ranges().reserve(KEY, 10, 0));
                target.replicate(false);
                target.cutAtWait(() -> {
                });
                assertLost(() -> store.ranges().reserve(KEY, 10, 0));
                assertEquals(List.of(), redis.waits());
                assertEquals(List.of(ACKNOWLEDGED, REPLAYED), target.waits());
            }
        }
    }

    @Test
    void aCallThatStartsWhileDisconnectedSucceeds() throws InterruptedException {
        RedisClient client = RedisClient.create(redis.uri());
        try (StatefulRedisConnection<String, String> connection = client.connect()) {
            redis.hold();
            redis.cut();
            redis.awaitClient();
            // The server lets the client in only once the call has begun.
            RedisScripts scripts = LettuceRedisScripts.of(intercepted(connection, method -> {
                if ("addListener".equals(method)) {
                    assertFalse(connection.isOpen());
                    redis.release();
                }
                return null;
            }), TIMEOUT, 1);
            assertEquals(new Range(0, 10), new RedisStore(scripts).reserve(KEY, 10, 0));
            assertEquals(List.of(ACKNOWLEDGED), redis.waits());
        } finally {
            client.shutdown();
        }
    }

    @Test
    void aCallLeavesNoListenerBehind() {
        List<String> listeners = new ArrayList<>();
        RedisClient client = RedisClient.create(redis.uri());
        try (StatefulRedisConnection<String, String> connection = client.connect()) {
            StatefulRedisConnection<String, String> counted = intercepted(connection, method -> {
                if (method.endsWith("Listener")) {
                    listeners.add(method);
                }
                return null;
            });
            new RedisStore(LettuceRedisScripts.of(counted, TIMEOUT, 0)).reserve(KEY, 10, 0);
            assertEquals(List.of(), listeners, "no WAIT, nothing to watch");
            RedisStore store = new RedisStore(LettuceRedisScripts.of(counted, TIMEOUT, 1));
            store.reserve(KEY, 10, 0);
            assertEquals(List.of("addListener", "removeListener"), listeners);
            redis.replicate(false);
            assertThat(assertThrows(RedisStoreException.class, () -> store.reserve(KEY, 10, 0)).getMessage(),
                containsString("acknowledged by 0 of 1 replicas"));
            assertEquals(List.of("addListener", "removeListener", "addListener", "removeListener"), listeners, "after a failure too");
        } finally {
            client.shutdown();
        }
    }

    // A cluster node connection being closed: its buffered WAIT may be answered elsewhere before the disconnect is told.
    @Test
    void aWaitAnsweredWhileTheConnectionIsClosedDoesNotAcknowledge() {
        RedisClient client = RedisClient.create(redis.uri());
        try (StatefulRedisConnection<String, String> connection = client.connect()) {
            RedisScripts scripts = LettuceRedisScripts.of(intercepted(connection, method -> "isOpen".equals(method) ? false : null), TIMEOUT, 1);
            assertLost(() -> new RedisStore(scripts).reserve(KEY, 10, 0));
            assertEquals(List.of(ACKNOWLEDGED), redis.waits());
        } finally {
            client.shutdown();
        }
    }

    @Test
    void aMasterReplicaConnectionCannotWait() {
        @SuppressWarnings("unchecked")
        StatefulRedisMasterReplicaConnection<String, String> connection = (StatefulRedisMasterReplicaConnection<String, String>) Proxy.newProxyInstance(
            WaitReplayTest.class.getClassLoader(), new Class<?>[] {StatefulRedisMasterReplicaConnection.class}, (proxy, method, args) -> null);
        assertThat(assertThrows(IllegalArgumentException.class, () -> LettuceRedisScripts.of(connection, TIMEOUT, 1)).getMessage(),
            containsString("needs a connection to the primary itself"));
        assertEquals(0, LettuceRedisScripts.of(connection, TIMEOUT, 0).replicas());
    }

    // It moves to another database, whose replicas have other writes, without a disconnect.
    @Test
    void aMultiDatabaseClientCannotWait() {
        MultiDbClient client = MultiDbClient.create(List.of(DatabaseConfig.builder(RedisURI.create(redis.uri()))
            .healthCheckStrategySupplier(HealthCheckStrategySupplier.NO_HEALTH_CHECK).build()));
        try {
            StoreConfig.Builder config = StoreConfig.builder("redis", RedisStoreProvider.TYPE).timeout(TIMEOUT).client(client);
            assertThat(assertThrows(IllegalArgumentException.class, () -> new RedisStoreProvider().open(config.option("wait", 1).build())).getMessage(),
                containsString("needs a connection to the primary itself"));
            try (Store store = new RedisStoreProvider().open(config.option("wait", "off").build())) {
                assertEquals(new Range(0, 10), store.ranges().reserve(KEY, 10, 0));
            }
        } finally {
            client.shutdown();
        }
    }

    /** The connection, telling {@code before} each method called on it; what it returns, unless null, is the answer. */
    @SuppressWarnings("unchecked")
    private static StatefulRedisConnection<String, String> intercepted(StatefulRedisConnection<String, String> connection, Function<String, Object> before) {
        return (StatefulRedisConnection<String, String>) Proxy.newProxyInstance(WaitReplayTest.class.getClassLoader(),
            new Class<?>[] {StatefulRedisConnection.class}, (proxy, method, args) -> {
                Object answer = before.apply(method.getName());
                if (answer != null) {
                    return answer;
                }
                try {
                    return method.invoke(connection, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            });
    }
}
