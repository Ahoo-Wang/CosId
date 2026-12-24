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

import me.ahoo.cosid.segment.Range;
import me.ahoo.cosid.store.Store;
import me.ahoo.cosid.store.StoreConfig;
import me.ahoo.cosid.store.StoreTimeoutException;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisCommandTimeoutException;
import io.lettuce.core.RedisConnectionException;
import io.lettuce.core.RedisConnectionStateListener;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.RedisReadOnlyException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.internal.HostAndPort;
import io.lettuce.core.masterreplica.StatefulRedisMasterReplicaConnection;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DnsResolvers;
import io.lettuce.core.resource.MappingSocketAddressResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * #1544: standalone and Sentinel store-managed Lettuce connections reconnect on {@code READONLY} replies and
 * consecutive command timeouts, configure {@code TCP_USER_TIMEOUT} when supported, and preserve {@code ConnectionWatch}
 * semantics across forced resets.
 */
class StandaloneReconnectTest {
    private static final String KEY = "ns/order";
    private static final List<String> KEYS = List.of("{ns/order}");
    private static final List<Object> REPLY = List.of("reserved", "10");
    private static final Duration TIMEOUT = Duration.ofMillis(200);

    private final FakeRedis primary1 = new FakeRedis();
    private final FakeRedis primary2 = new FakeRedis();
    private final FakeSentinel sentinel = new FakeSentinel(primary1.port());

    @AfterEach
    void close() {
        sentinel.close();
        primary1.close();
        primary2.close();
    }

    @Test
    void sentinelStoreReconnectsAfterReadOnlyReplyWithoutClientKill() {
        StoreConfig config = StoreConfig.builder("sentinel", RedisStoreProvider.TYPE)
            .timeout(Duration.ofSeconds(5))
            .option("uri", sentinel.uri())
            .option("wait", "off")
            .build();
        try (Store store = new RedisStoreProvider().open(config)) {
            assertEquals(new Range(0, 10), store.ranges().reserve(KEY, 10, 0));
            assertEquals(1, sentinel.lookups());

            // Primary demoted to read-only without closing existing TCP connections; Sentinel already promoted primary2.
            primary1.readOnly(true);
            sentinel.masterPort(primary2.port());

            RedisStoreException error = assertThrows(RedisStoreException.class, () -> store.ranges().reserve(KEY, 10, 0));
            assertInstanceOf(RedisReadOnlyException.class, error.getCause());

            // Next call reconnects via Sentinel and reaches primary2 immediately.
            assertEquals(new Range(0, 10), store.ranges().reserve(KEY, 10, 0));
            assertEquals(2, sentinel.lookups(), "Sentinel was queried again after READONLY");
            assertEquals(1, primary2.acceptedConnections());
        }
    }

    @Test
    void sentinelStoreReconnectsAfterConsecutiveTimeoutsWithoutTcpReset() {
        StoreConfig config = StoreConfig.builder("sentinel", RedisStoreProvider.TYPE)
            .timeout(TIMEOUT)
            .option("uri", sentinel.uri())
            .option("wait", "off")
            .build();
        try (Store store = new RedisStoreProvider().open(config)) {
            assertEquals(new Range(0, 10), store.ranges().reserve(KEY, 10, 0));
            assertEquals(1, sentinel.lookups());

            // Primary hangs without TCP FIN/RST; Sentinel already promoted primary2.
            primary1.hangScripts(10);
            sentinel.masterPort(primary2.port());

            for (int i = 0; i < LettuceRedisScripts.CONSECUTIVE_TIMEOUT_THRESHOLD; i++) {
                RedisStoreException error = assertThrows(RedisStoreException.class, () -> store.ranges().reserve(KEY, 10, 0));
                assertInstanceOf(StoreTimeoutException.class, error.getCause());
                if (i < LettuceRedisScripts.CONSECUTIVE_TIMEOUT_THRESHOLD - 1) {
                    assertEquals(1, sentinel.lookups(), "no reconnect before threshold");
                }
            }

            // Next call reconnects via Sentinel to primary2.
            assertEquals(new Range(0, 10), store.ranges().reserve(KEY, 10, 0));
            assertEquals(2, sentinel.lookups(), "Sentinel was queried again after consecutive timeouts");
            assertEquals(1, primary2.acceptedConnections());
        }
    }

    @Test
    void consecutiveTimeoutCounterResetsOnSuccess() {
        StoreConfig config = StoreConfig.builder("sentinel", RedisStoreProvider.TYPE)
            .timeout(TIMEOUT)
            .option("uri", sentinel.uri())
            .option("wait", "off")
            .build();
        try (Store store = new RedisStoreProvider().open(config)) {
            assertEquals(new Range(0, 10), store.ranges().reserve(KEY, 10, 0));
            assertEquals(1, sentinel.lookups());

            // Two timeouts (< threshold 3), then a success resets the counter.
            primary1.hangScripts(2);
            assertThrows(RedisStoreException.class, () -> store.ranges().reserve(KEY, 10, 0));
            assertThrows(RedisStoreException.class, () -> store.ranges().reserve(KEY, 10, 0));
            primary1.releaseStalled();
            assertEquals(new Range(30, 40), store.ranges().reserve(KEY, 10, 0));
            assertEquals(1, sentinel.lookups());

            // Two more timeouts still stay below threshold because the counter was reset.
            primary1.hangScripts(2);
            assertThrows(RedisStoreException.class, () -> store.ranges().reserve(KEY, 10, 0));
            assertThrows(RedisStoreException.class, () -> store.ranges().reserve(KEY, 10, 0));
            primary1.releaseStalled();
            assertEquals(new Range(60, 70), store.ranges().reserve(KEY, 10, 0));
            assertEquals(1, sentinel.lookups(), "intervening success prevented unnecessary reconnect");
        }
    }

    @Test
    void standaloneClientReconnectsAfterReadOnlyReplyAndConsecutiveTimeouts() {
        AtomicReference<FakeRedis> serving = new AtomicReference<>(primary1);
        ClientResources resources = ClientResources.builder()
            .socketAddressResolver(MappingSocketAddressResolver.create(DnsResolvers.UNRESOLVED,
                address -> HostAndPort.of("127.0.0.1", serving.get().port())))
            .build();
        RedisClient client = RedisClient.create(resources, RedisURI.create("redis://redis:6379"));
        try (Store store = new RedisStoreProvider().open(StoreConfig.builder("standalone", RedisStoreProvider.TYPE)
            .timeout(TIMEOUT)
            .option("wait", "off")
            .client(client)
            .build())) {
            assertEquals(new Range(0, 10), store.ranges().reserve(KEY, 10, 0));

            primary1.readOnly(true);
            serving.set(primary2);

            RedisStoreException readOnly = assertThrows(RedisStoreException.class, () -> store.ranges().reserve(KEY, 10, 0));
            assertThat(readOnly.getMessage(), containsString("READONLY"));
            assertEquals(new Range(0, 10), store.ranges().reserve(KEY, 10, 0));
            assertEquals(1, primary2.acceptedConnections());

            // Now primary2 hangs; switch resolver back to a healthy primary1.
            primary1.readOnly(false);
            primary2.hangScripts(10);
            serving.set(primary1);

            for (int i = 0; i < LettuceRedisScripts.CONSECUTIVE_TIMEOUT_THRESHOLD; i++) {
                RedisStoreException timeout = assertThrows(RedisStoreException.class, () -> store.ranges().reserve(KEY, 10, 0));
                assertInstanceOf(StoreTimeoutException.class, timeout.getCause());
            }
            assertEquals(new Range(10, 20), store.ranges().reserve(KEY, 10, 0));
            assertEquals(2, primary1.acceptedConnections());
        } finally {
            client.shutdown();
            resources.shutdown();
        }
    }

    @Test
    void injectedConnectionIsNeverClosedOnReadOnlyOrTimeouts() {
        RedisClient client = RedisClient.create(primary1.uri());
        try (StatefulRedisConnection<String, String> shared = client.connect()) {
            StoreConfig config = StoreConfig.builder("shared", RedisStoreProvider.TYPE)
                .timeout(TIMEOUT)
                .option("wait", "off")
                .client(shared)
                .build();
            try (Store store = new RedisStoreProvider().open(config)) {
                assertEquals(new Range(0, 10), store.ranges().reserve(KEY, 10, 0));
                primary1.readOnly(true);
                assertThrows(RedisStoreException.class, () -> store.ranges().reserve(KEY, 10, 0));
                assertTrue(shared.isOpen(), "injected connection must stay open after READONLY");

                primary1.readOnly(false);
                primary1.hangScripts(3);
                for (int i = 0; i < 3; i++) {
                    assertThrows(RedisStoreException.class, () -> store.ranges().reserve(KEY, 10, 0));
                }
                assertTrue(shared.isOpen(), "injected connection must stay open after timeouts");
            }
            assertTrue(shared.isOpen(), "closing store leaves injected connection open");
        } finally {
            client.shutdown();
        }
    }

    @Test
    void forcedResetPreservesConnectionWatchSemanticsDuringPendingWait() throws Exception {
        CountDownLatch waitStarted = new CountDownLatch(1);
        Done<Long> pendingWait = new Done<>();
        AtomicBoolean failReadOnly = new AtomicBoolean();
        FakeConnection first = new FakeConnection(command -> {
            if ("evalsha".equals(command)) {
                if (failReadOnly.get()) {
                    return completedExceptionally(new RedisReadOnlyException("READONLY You can't write against a read only replica."));
                }
                return completed(REPLY);
            }
            if ("waitForReplication".equals(command)) {
                waitStarted.countDown();
                return pendingWait;
            }
            throw new UnsupportedOperationException(command);
        });
        FakeConnection second = new FakeConnection(command -> switch (command) {
            case "evalsha" -> completed(REPLY);
            case "waitForReplication" -> completed(1L);
            default -> throw new UnsupportedOperationException(command);
        });
        // Even if WAIT answers 1 right as the forced reset closes the old connection, ConnectionWatch must reject it.
        first.onCloseAsync(() -> pendingWait.complete(1L));

        AtomicInteger connects = new AtomicInteger();
        try (LettuceRedisScripts.ManagedConnection managed = new LettuceRedisScripts.ManagedConnection(first.proxy(), () -> {
            connects.incrementAndGet();
            return second.proxy();
        }, Duration.ofSeconds(5), 1)) {
            LettuceRedisScripts scripts = LettuceRedisScripts.of(managed, Duration.ofSeconds(5), 1);
            try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
                Future<List<Object>> inFlight = executor.submit(() -> scripts.eval("sha", "script", KEYS, List.of("1")));
                assertTrue(waitStarted.await(5, TimeUnit.SECONDS));

                // Another call receives READONLY and forces a connection reset while Thread 1's WAIT is pending.
                failReadOnly.set(true);
                assertThrows(RedisStoreException.class, () -> scripts.eval("sha", "script", KEYS, List.of("1")));
                assertEquals(1, first.closeAsyncCount.get());

                // Thread 1's call MUST fail and never treat WAIT as confirming the write.
                Throwable cause = assertThrows(Exception.class, () -> inFlight.get(5, TimeUnit.SECONDS)).getCause();
                RedisStoreException lost = assertInstanceOf(RedisStoreException.class, cause);
                assertThat(lost.getMessage(), containsString("The connection to Redis was lost before WAIT 1 confirmed the write"));

                // The next call opens the replacement connection and succeeds.
                assertEquals(REPLY, scripts.eval("sha", "script", KEYS, List.of("1")));
                assertEquals(1, connects.get());
            }
        }
        assertEquals(1, second.closeCount.get(), "closing managed connection closes the replacement connection");
    }

    @Test
    void concurrentReadOnlyStormResetsOnceAndReconnectsSingleFlight() throws Exception {
        int threads = 12;
        // All Wave-1 threads acquire the first connection before any of them receives READONLY,
        // guaranteeing a true concurrent reset storm on the same connection instance.
        CyclicBarrier failBarrier = new CyclicBarrier(threads);
        FakeConnection first = new FakeConnection(command -> {
            try {
                failBarrier.await(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return completedExceptionally(new RedisReadOnlyException("READONLY You can't write against a read only replica."));
        });
        FakeConnection second = new FakeConnection(command -> completed(REPLY));
        AtomicInteger connects = new AtomicInteger();
        CountDownLatch connectEntered = new CountDownLatch(1);
        CountDownLatch allowConnect = new CountDownLatch(1);

        try (LettuceRedisScripts.ManagedConnection managed = new LettuceRedisScripts.ManagedConnection(first.proxy(), () -> {
            connects.incrementAndGet();
            connectEntered.countDown();
            try {
                assertTrue(allowConnect.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return second.proxy();
        }, Duration.ofSeconds(5), 0)) {
            LettuceRedisScripts scripts = LettuceRedisScripts.of(managed, Duration.ofSeconds(5), 0);
            try (ExecutorService executor = Executors.newFixedThreadPool(threads)) {
                // Wave 1: all threads fail concurrently on the first connection with READONLY.
                List<Future<?>> failures = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    failures.add(executor.submit(() -> {
                        assertThrows(RedisStoreException.class, () -> scripts.eval("sha", "script", KEYS, List.of("1")));
                        return null;
                    }));
                }
                for (Future<?> failure : failures) {
                    failure.get(5, TimeUnit.SECONDS);
                }
                assertEquals(1, first.closeAsyncCount.get(), "first connection reset only once despite concurrent READONLYs");

                // Wave 2: all threads call eval concurrently while current == null; only one connect runs.
                CyclicBarrier reconnectBarrier = new CyclicBarrier(threads);
                List<Future<List<Object>>> successes = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    successes.add(executor.submit(() -> {
                        reconnectBarrier.await(5, TimeUnit.SECONDS);
                        return scripts.eval("sha", "script", KEYS, List.of("1"));
                    }));
                }
                assertTrue(connectEntered.await(5, TimeUnit.SECONDS));
                allowConnect.countDown();
                for (Future<List<Object>> success : successes) {
                    assertEquals(REPLY, success.get(5, TimeUnit.SECONDS));
                }
                assertEquals(1, connects.get(), "single-flight reconnect opened exactly one new connection");
            }
        }
        assertEquals(1, second.closeCount.get());
    }

    @Test
    void closingWhileReconnectIsInFlightClosesTheOpenedConnectionWithoutLeaking() throws Exception {
        FakeConnection first = new FakeConnection(command ->
            completedExceptionally(new RedisReadOnlyException("READONLY replica")));
        FakeConnection leaked = new FakeConnection(command -> completed(REPLY));
        CountDownLatch inConnect = new CountDownLatch(1);
        CountDownLatch finishConnect = new CountDownLatch(1);
        AtomicInteger connects = new AtomicInteger();

        LettuceRedisScripts.ManagedConnection managed = new LettuceRedisScripts.ManagedConnection(first.proxy(), () -> {
            connects.incrementAndGet();
            inConnect.countDown();
            try {
                assertTrue(finishConnect.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return leaked.proxy();
        }, Duration.ofSeconds(5), 0);
        LettuceRedisScripts scripts = LettuceRedisScripts.of(managed, Duration.ofSeconds(5), 0);

        // Trigger reset so current becomes null.
        assertThrows(RedisStoreException.class, () -> scripts.eval("sha", "script", KEYS, List.of("1")));
        assertEquals(1, first.closeAsyncCount.get());

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> reconnecting = executor.submit(() -> scripts.eval("sha", "script", KEYS, List.of("1")));
            assertTrue(inConnect.await(5, TimeUnit.SECONDS));

            // Close completes without deadlocking on the in-flight connect.
            managed.close();
            // Idempotent second close.
            managed.close();
            finishConnect.countDown();

            Throwable cause = assertThrows(Exception.class, () -> reconnecting.get(5, TimeUnit.SECONDS)).getCause();
            RedisStoreException closed = assertInstanceOf(RedisStoreException.class, cause);
            assertThat(closed.getMessage(), containsString("closed"));
            assertEquals(1, leaked.closeAsyncCount.get(), "connection opened during close was immediately closed");

            // Further calls fail immediately without invoking connect again.
            assertThrows(RedisStoreException.class, () -> scripts.eval("sha", "script", KEYS, List.of("1")));
            assertEquals(1, connects.get());
        }
    }

    @Test
    void failedReconnectLeavesSlotOpenForSubsequentRecovery() {
        FakeConnection first = new FakeConnection(command ->
            completedExceptionally(new RedisReadOnlyException("READONLY replica")));
        FakeConnection third = new FakeConnection(command -> completed(REPLY));
        AtomicInteger attempts = new AtomicInteger();

        try (LettuceRedisScripts.ManagedConnection managed = new LettuceRedisScripts.ManagedConnection(first.proxy(), () -> {
            if (attempts.incrementAndGet() == 1) {
                throw new RedisConnectionException("Sentinel election in progress");
            }
            return third.proxy();
        }, Duration.ofSeconds(5), 0)) {
            LettuceRedisScripts scripts = LettuceRedisScripts.of(managed, Duration.ofSeconds(5), 0);
            assertThrows(RedisStoreException.class, () -> scripts.eval("sha", "script", KEYS, List.of("1")));

            RedisStoreException connectFailed = assertThrows(RedisStoreException.class,
                () -> scripts.eval("sha", "script", KEYS, List.of("1")));
            assertInstanceOf(RedisConnectionException.class, connectFailed.getCause());

            assertEquals(REPLY, scripts.eval("sha", "script", KEYS, List.of("1")));
            assertEquals(2, attempts.get());
        }
        assertEquals(1, third.closeCount.get());
    }

    @Test
    void staleTimeoutsAndNonTimeoutErrorsDoNotTriggerSpuriousReset() {
        AtomicInteger call = new AtomicInteger();
        FakeConnection first = new FakeConnection(command -> switch (call.incrementAndGet()) {
            case 1, 2 -> completedExceptionally(new RedisCommandTimeoutException("timeout"));
            case 3 -> completedExceptionally(new RedisCommandExecutionException("ERR server replied"));
            case 4, 5 -> completedExceptionally(new RedisCommandTimeoutException("timeout"));
            case 6 -> completedExceptionally(new RedisCommandTimeoutException("timeout"));
            default -> completed(REPLY);
        });
        FakeConnection second = new FakeConnection(command -> completed(REPLY));
        AtomicInteger connects = new AtomicInteger();

        try (LettuceRedisScripts.ManagedConnection managed = new LettuceRedisScripts.ManagedConnection(first.proxy(), () -> {
            connects.incrementAndGet();
            return second.proxy();
        }, Duration.ofSeconds(5), 0, 3)) {
            LettuceRedisScripts scripts = LettuceRedisScripts.of(managed, Duration.ofSeconds(5), 0);
            // 2 timeouts -> 1 non-READONLY server reply (resets counter) -> 2 timeouts: still no reconnect.
            for (int i = 0; i < 5; i++) {
                assertThrows(RedisStoreException.class, () -> scripts.eval("sha", "script", KEYS, List.of("1")));
            }
            assertEquals(0, first.closeAsyncCount.get(), "server error reset consecutive timeout counter");

            // 3rd consecutive timeout triggers reset.
            assertThrows(RedisStoreException.class, () -> scripts.eval("sha", "script", KEYS, List.of("1")));
            assertEquals(1, first.closeAsyncCount.get());

            // Reconnects to second connection; stale timeout callback for first connection is ignored.
            assertEquals(REPLY, scripts.eval("sha", "script", KEYS, List.of("1")));
            assertEquals(1, connects.get());
            for (int i = 0; i < 5; i++) {
                managed.onTimeout(first.proxy());
            }
            assertEquals(0, second.closeAsyncCount.get(), "stale timeouts on old connection must not reset new connection");
        }
    }

    @Test
    void classifiesReadOnlyAndTimeoutCauses() {
        assertTrue(LettuceRedisScripts.isReadOnly(new RedisReadOnlyException("READONLY replica")));
        assertTrue(LettuceRedisScripts.isReadOnly(new RedisCommandExecutionException("READONLY You can't write against a read only replica.")));
        assertTrue(LettuceRedisScripts.isReadOnly(new RuntimeException(new RedisReadOnlyException("READONLY"))));
        assertFalse(LettuceRedisScripts.isReadOnly(new RedisCommandExecutionException("ERR something else")));
        assertFalse(LettuceRedisScripts.isReadOnly(null));

        assertTrue(LettuceRedisScripts.isTimeout(new StoreTimeoutException("timeout", new TimeoutException())));
        assertTrue(LettuceRedisScripts.isTimeout(new TimeoutException("timeout")));
        assertTrue(LettuceRedisScripts.isTimeout(new RedisCommandTimeoutException("timeout")));
        assertTrue(LettuceRedisScripts.isTimeout(new RuntimeException(new TimeoutException())));
        assertFalse(LettuceRedisScripts.isTimeout(new RedisConnectionException("down")));
        assertFalse(LettuceRedisScripts.isTimeout(null));
    }

    @Test
    void validatesManagedConnectionArguments() {
        FakeConnection connection = new FakeConnection(command -> completed(REPLY));
        assertThrows(IllegalArgumentException.class, () -> new LettuceRedisScripts.ManagedConnection(connection.proxy(), connection::proxy, Duration.ZERO, 0));
        assertThrows(IllegalArgumentException.class, () -> new LettuceRedisScripts.ManagedConnection(connection.proxy(), connection::proxy, Duration.ofSeconds(1), -1));
        assertThrows(IllegalArgumentException.class, () -> new LettuceRedisScripts.ManagedConnection(connection.proxy(), connection::proxy, Duration.ofSeconds(1), 0, 0));
        @SuppressWarnings("unchecked")
        StatefulRedisMasterReplicaConnection<String, String> masterReplica = (StatefulRedisMasterReplicaConnection<String, String>) Proxy.newProxyInstance(
            StandaloneReconnectTest.class.getClassLoader(), new Class<?>[] {StatefulRedisMasterReplicaConnection.class}, (proxy, method, args) -> null);
        assertThrows(IllegalArgumentException.class, () -> new LettuceRedisScripts.ManagedConnection(masterReplica, () -> masterReplica, Duration.ofSeconds(1), 1));
    }

    @Test
    void socketOptionsEnablesTcpUserTimeoutOnlyWhenSupportedAndBoundsDuration() {
        SocketOptions supported = RedisStoreProvider.socketOptions(Duration.ofSeconds(2), true);
        assertTrue(supported.isEnableTcpUserTimeout());
        assertEquals(Duration.ofSeconds(2), supported.getTcpUserTimeout().getTcpUserTimeout());

        SocketOptions floored = RedisStoreProvider.socketOptions(Duration.ofMillis(200), true);
        assertEquals(Duration.ofMillis(RedisStoreProvider.MIN_TCP_USER_TIMEOUT_MILLIS), floored.getTcpUserTimeout().getTcpUserTimeout());

        SocketOptions subMs = RedisStoreProvider.socketOptions(Duration.ofNanos(1), true);
        assertEquals(Duration.ofMillis(RedisStoreProvider.MIN_TCP_USER_TIMEOUT_MILLIS), subMs.getTcpUserTimeout().getTcpUserTimeout());

        SocketOptions capped = RedisStoreProvider.socketOptions(Duration.ofDays(30), true);
        assertEquals(Duration.ofMillis(Integer.MAX_VALUE), capped.getTcpUserTimeout().getTcpUserTimeout());

        SocketOptions unsupported = RedisStoreProvider.socketOptions(Duration.ofSeconds(2), false);
        assertFalse(unsupported.isEnableTcpUserTimeout());

        assertEquals(RedisStoreProvider.isTcpUserTimeoutSupported(), RedisStoreProvider.socketOptions(Duration.ofSeconds(2)).isEnableTcpUserTimeout());
    }

    private static <T> Done<T> completed(T value) {
        Done<T> done = new Done<>();
        done.complete(value);
        return done;
    }

    private static <T> Done<T> completedExceptionally(Throwable error) {
        Done<T> done = new Done<>();
        done.completeExceptionally(error);
        return done;
    }

    private static final class Done<T> extends CompletableFuture<T> implements RedisFuture<T> {
        @Override
        public String getError() {
            return null;
        }

        @Override
        public boolean await(long timeout, TimeUnit unit) {
            return true;
        }
    }

    /** In-memory {@link StatefulRedisConnection} double tracking listeners, open state, and close calls. */
    private static final class FakeConnection {
        private final Function<String, RedisFuture<?>> handler;
        private final List<RedisConnectionStateListener> listeners = new CopyOnWriteArrayList<>();
        private final AtomicBoolean open = new AtomicBoolean(true);
        private final AtomicInteger closeCount = new AtomicInteger();
        private final AtomicInteger closeAsyncCount = new AtomicInteger();
        private final StatefulRedisConnection<String, String> proxy;
        private volatile Runnable onCloseAsync = () -> {
        };

        @SuppressWarnings("unchecked")
        FakeConnection(Function<String, RedisFuture<?>> handler) {
            this.handler = handler;
            RedisAsyncCommands<String, String> async = (RedisAsyncCommands<String, String>) Proxy.newProxyInstance(
                FakeConnection.class.getClassLoader(), new Class<?>[] {RedisAsyncCommands.class},
                (p, method, args) -> this.handler.apply(method.getName()));
            this.proxy = (StatefulRedisConnection<String, String>) Proxy.newProxyInstance(
                FakeConnection.class.getClassLoader(), new Class<?>[] {StatefulRedisConnection.class},
                (p, method, args) -> switch (method.getName()) {
                    case "async" -> async;
                    case "isOpen" -> open.get();
                    case "addListener" -> {
                        if (args[0] instanceof RedisConnectionStateListener listener) {
                            listeners.add(listener);
                        }
                        yield null;
                    }
                    case "removeListener" -> {
                        if (args[0] instanceof RedisConnectionStateListener listener) {
                            listeners.remove(listener);
                        }
                        yield null;
                    }
                    case "close" -> {
                        open.set(false);
                        closeCount.incrementAndGet();
                        listeners.forEach(listener -> listener.onRedisDisconnected(null));
                        yield null;
                    }
                    case "closeAsync" -> {
                        open.set(false);
                        closeAsyncCount.incrementAndGet();
                        listeners.forEach(listener -> listener.onRedisDisconnected(null));
                        onCloseAsync.run();
                        yield CompletableFuture.completedFuture(null);
                    }
                    case "equals" -> p == args[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "toString" -> "FakeConnection@" + Integer.toHexString(System.identityHashCode(p));
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        }

        void onCloseAsync(Runnable action) {
            this.onCloseAsync = action;
        }

        StatefulRedisConnection<String, String> proxy() {
            return proxy;
        }
    }

    /** Minimal RESP2 Sentinel answering {@code SENTINEL get-master-addr-by-name}. */
    static final class FakeSentinel implements AutoCloseable {
        private final ServerSocket server;
        private final AtomicInteger masterPort;
        private final AtomicInteger lookups = new AtomicInteger();

        FakeSentinel(int initialMasterPort) {
            this.masterPort = new AtomicInteger(initialMasterPort);
            try {
                this.server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        Socket client = server.accept();
                        Thread.ofVirtual().start(() -> serve(client));
                    }
                } catch (IOException closed) {
                    // closed
                }
            });
        }

        String uri() {
            return "redis-sentinel://127.0.0.1:" + server.getLocalPort() + "?sentinelMasterId=mymaster";
        }

        void masterPort(int port) {
            masterPort.set(port);
        }

        int lookups() {
            return lookups.get();
        }

        @Override
        public void close() {
            try {
                server.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private void serve(Socket client) {
            try (client) {
                DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream()));
                OutputStream out = client.getOutputStream();
                while (true) {
                    String[] command = new String[number(in)];
                    for (int i = 0; i < command.length; i++) {
                        command[i] = new String(in.readNBytes(number(in)), StandardCharsets.UTF_8);
                        in.skipNBytes(2);
                    }
                    String reply = reply(command);
                    out.write(reply.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            } catch (IOException gone) {
                // client closed
            }
        }

        private String reply(String[] command) {
            String name = command[0].toUpperCase(Locale.ROOT);
            return switch (name) {
                case "HELLO" -> "-ERR unknown command 'HELLO'\r\n";
                case "PING" -> "+PONG\r\n";
                case "SENTINEL" -> {
                    if (command.length >= 2 && "get-master-addr-by-name".equalsIgnoreCase(command[1])) {
                        lookups.incrementAndGet();
                        String port = Integer.toString(masterPort.get());
                        yield "*2\r\n$9\r\n127.0.0.1\r\n$" + port.length() + "\r\n" + port + "\r\n";
                    }
                    yield "+OK\r\n";
                }
                default -> "+OK\r\n";
            };
        }

        private static int number(DataInputStream in) throws IOException {
            StringBuilder line = new StringBuilder();
            for (int c = in.read(); c != '\r'; c = in.read()) {
                if (c < 0) {
                    throw new EOFException();
                }
                line.append((char) c);
            }
            in.skipNBytes(1);
            return Integer.parseInt(line.substring(1));
        }
    }
}
