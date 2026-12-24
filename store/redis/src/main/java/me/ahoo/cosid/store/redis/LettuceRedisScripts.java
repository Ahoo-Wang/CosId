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

import me.ahoo.cosid.store.StoreTimeoutException;

import io.lettuce.core.RedisChannelHandler;
import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisCommandTimeoutException;
import io.lettuce.core.RedisConnectionException;
import io.lettuce.core.RedisConnectionStateListener;
import io.lettuce.core.RedisException;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.RedisNoScriptException;
import io.lettuce.core.RedisReadOnlyException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisScriptingAsyncCommands;
import io.lettuce.core.cluster.SlotHash;
import io.lettuce.core.cluster.api.StatefulRedisClusterConnection;
import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands;
import io.lettuce.core.cluster.models.partitions.RedisClusterNode;
import io.lettuce.core.masterreplica.StatefulRedisMasterReplicaConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * {@link RedisScripts} on a Lettuce connection, standalone or Redis Cluster (06-stores.md §2.2).
 *
 * <p>Each call waits at most the timeout for its reply. With {@code replicas > 0} it then runs
 * {@code WAIT replicas timeout} on the same connection (in a cluster: the connection to the node of the keys, the one
 * that ran the script) and fails with {@link RedisStoreException} when fewer replicas acknowledged. {@code WAIT}
 * blocks the connection it runs on, so give this class a connection of its own, never a shared multiplexed one: the
 * {@link RedisStoreProvider} does.
 *
 * <p>A call whose connection drops after the script and before the {@code WAIT} is answered fails too, whatever
 * {@code WAIT} answers: Lettuce replays it on the connection it opens next, and there the answer does not vouch for the
 * write. Whether a replica has it is unknown.
 *
 * <p>In a cluster with replicas to wait for, the script runs on the connection to the node of its keys, which bypasses
 * Lettuce's routing: a {@code MOVED} or {@code ASK} reply, which Redis gives instead of running the script, is followed
 * here (#1437). {@code MOVED} refreshes the topology and runs the call on the node it names; {@code ASK} runs it there
 * once, after {@code ASKING}. The script and its {@code WAIT} still share that node's connection. No other failure is
 * retried: whether a write ran is unknown then.
 */
public final class LettuceRedisScripts implements RedisScripts {
    private static final Logger log = LoggerFactory.getLogger(LettuceRedisScripts.class);
    /** The redirects one call follows: a slot moved, then migrating, is two. */
    static final int MAX_REDIRECTS = 2;
    /** Consecutive command timeouts on a store-managed standalone or Sentinel connection before resetting it. */
    static final int CONSECUTIVE_TIMEOUT_THRESHOLD = 3;
    private final Targets targets;
    private final Duration timeout;
    private final int replicas;

    private LettuceRedisScripts(Targets targets, Duration timeout, int replicas) {
        this.targets = targets;
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be positive: " + timeout);
        }
        if (replicas < 0) {
            throw new IllegalArgumentException("replicas must not be negative: " + replicas);
        }
        this.replicas = replicas;
    }

    /**
     * Scripts on a standalone (or primary) connection.
     *
     * @param connection the connection, UTF-8 string codec
     * @param timeout    how long a call waits for each reply, and the {@code WAIT} timeout
     * @param replicas   how many replicas must acknowledge each write; 0 runs no {@code WAIT}
     * @return the scripts
     * @throws IllegalArgumentException with replicas to wait for on a master/replica connection or on one of a
     *                                  {@code MultiDbClient}, which do not tell when they go on with another connection
     */
    public static LettuceRedisScripts of(StatefulRedisConnection<String, String> connection, Duration timeout, int replicas) {
        Objects.requireNonNull(connection, "connection");
        validateConnection(connection, replicas);
        return new LettuceRedisScripts(Targets.fixed(Target.on(connection, false)), timeout, replicas);
    }

    static LettuceRedisScripts of(ManagedConnection connection, Duration timeout, int replicas) {
        Objects.requireNonNull(connection, "connection");
        return new LettuceRedisScripts(new Targets() {
            @Override
            public Target of(String key) {
                return Target.on(connection.acquire(), false);
            }

            @Override
            public Target redirected(Redirect redirect) {
                throw new RedisStoreException("Redis redirected a call outside a cluster: " + redirect);
            }

            @Override
            public void onSuccess(Target target) {
                connection.onSuccess(target.connection());
            }

            @Override
            public void onReadOnly(Target target) {
                connection.reset(target.connection(), "READONLY reply");
            }

            @Override
            public void onTimeout(Target target) {
                connection.onTimeout(target.connection());
            }

            @Override
            public void onConnectionFailure(Target target) {
                connection.reset(target.connection(), "connection failure");
            }
        }, timeout, replicas);
    }

    /**
     * Scripts on a Redis Cluster connection; the keys of a call share a hash tag, so it runs on one node.
     *
     * @param connection the connection, UTF-8 string codec
     * @param timeout    how long a call waits for each reply, and the {@code WAIT} timeout
     * @param replicas   how many replicas of the node must acknowledge each write; 0 runs no {@code WAIT}
     * @return the scripts
     */
    public static LettuceRedisScripts of(StatefulRedisClusterConnection<String, String> connection, Duration timeout, int replicas) {
        return of(connection, timeout, replicas, () -> {
        });
    }

    /**
     * Scripts on a Redis Cluster connection; the keys of a call share a hash tag, so it runs on one node.
     *
     * @param connection      the connection, UTF-8 string codec
     * @param timeout         how long a call waits for each reply, and the {@code WAIT} timeout
     * @param replicas        how many replicas of the node must acknowledge each write; 0 runs no {@code WAIT}
     * @param refreshTopology reloads the cluster topology of the connection, such as {@code RedisClusterClient::refreshPartitions}:
     *                        run when a node answers {@code MOVED}, as Lettuce's own routing would
     * @return the scripts
     */
    public static LettuceRedisScripts of(StatefulRedisClusterConnection<String, String> connection, Duration timeout, int replicas,
                                         Runnable refreshTopology) {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(refreshTopology, "refreshTopology");
        if (replicas == 0) {
            // No WAIT: let the cluster connection route the script, and follow MOVED redirects.
            Target routed = new Target(null, connection.async(), connection.async(), false);
            return new LettuceRedisScripts(Targets.fixed(routed), timeout, replicas);
        }
        // WAIT counts the replicas that acknowledged the writes of the connection it runs on, so the script and its WAIT
        // must share one connection: the one to the node serving the key, taken once per call (B-B1).
        return new LettuceRedisScripts(new Targets() {
            @Override
            public Target of(String key) {
                RedisClusterNode node = connection.getPartitions().getPartitionBySlot(SlotHash.getSlot(key));
                if (node == null) {
                    refresh(refreshTopology);
                    throw new RedisStoreException("No Redis Cluster node serves the key " + key);
                }
                StatefulRedisConnection<String, String> nodeConnection;
                try {
                    nodeConnection = connection.getConnection(node.getNodeId());
                } catch (RedisException e) {
                    refresh(refreshTopology);
                    throw new RedisStoreException("Redis failed: " + e.getMessage(), e);
                }
                return Target.on(nodeConnection, false);
            }

            @Override
            public Target redirected(Redirect redirect) {
                if (!redirect.ask()) {
                    // The slot moved for good: later calls find its node in the refreshed topology.
                    refresh(refreshTopology);
                }
                return Target.on(connection.getConnection(redirect.host(), redirect.port()), redirect.ask());
            }

            @Override
            public void onReadOnly(Target target) {
                refresh(refreshTopology);
            }

            @Override
            public void onConnectionFailure(Target target) {
                refresh(refreshTopology);
            }
        }, timeout, replicas);
    }

    private static void validateConnection(StatefulRedisConnection<String, String> connection, int replicas) {
        // The connections of a MultiDbClient are told by their package: older Lettuce versions do not have them.
        if (replicas > 0 && (connection instanceof StatefulRedisMasterReplicaConnection
            || connection.getClass().getName().startsWith("io.lettuce.core.failover."))) {
            throw new IllegalArgumentException("WAIT " + replicas + " needs a connection to the primary itself: a master/replica or multi-database"
                + " connection does not tell when it goes on with another one. Connect to the primary, or set wait to off (0 replicas)");
        }
    }

    /**
     * The replicas connected to the server, from {@code INFO replication}: what {@code wait=auto} waits for.
     *
     * @param connection the connection
     * @param timeout    how long to wait for the reply
     * @return {@code connected_slaves}
     */
    public static int connectedReplicas(StatefulRedisConnection<String, String> connection, Duration timeout) {
        String info = await(connection.async().info("replication"), timeout);
        for (String line : info.split("\\R")) {
            if (line.startsWith("connected_slaves:")) {
                return Integer.parseInt(line.substring("connected_slaves:".length()).trim());
            }
        }
        return 0;
    }

    /**
     * The fewest replicas any primary of the cluster has: what {@code wait=auto} waits for (capped at 1 by the provider).
     * Each primary serving slots is asked for its own: the more of its connected replicas ({@code INFO replication},
     * what {@code WAIT} counts) and the replicas the cluster bus knows ({@code CLUSTER REPLICAS}, connected or not). The
     * cluster topology alone is not enough: on Redis 7.0 it may list replicas in sync as primaries without slots, so
     * {@code auto} would resolve to 0 and never {@code WAIT}. When some primaries have replicas and others none,
     * {@code WAIT} would fail every write of the latter, and skipping it would drop the guarantee of the former, so this
     * fails.
     *
     * @param connection the connection
     * @param timeout    how long to wait for each reply
     * @return the replica count of the primary with the fewest replicas
     * @throws RedisStoreException when no primary serves slots, or some primaries have replicas and others none
     */
    public static int fewestReplicas(StatefulRedisClusterConnection<String, String> connection, Duration timeout) {
        Map<String, Integer> replicas = new TreeMap<>();
        for (RedisClusterNode node : connection.getPartitions()) {
            if (node.is(RedisClusterNode.NodeFlag.UPSTREAM) && !node.getSlots().isEmpty()) {
                String nodeId = node.getNodeId();
                StatefulRedisConnection<String, String> primary = connection.getConnection(nodeId);
                int known = await(primary.async().clusterReplicas(nodeId), timeout).size();
                replicas.put(node.getUri() + " " + nodeId, Math.max(connectedReplicas(primary, timeout), known));
            }
        }
        if (replicas.isEmpty()) {
            throw new RedisStoreException("No Redis Cluster primary serves slots: " + connection.getPartitions());
        }
        int fewest = Collections.min(replicas.values());
        if (fewest == 0 && Collections.max(replicas.values()) > 0) {
            throw new RedisStoreException("Some Redis Cluster primaries have replicas and others none, so wait=auto can neither WAIT nor skip it: "
                + replicas + "; set options.wait to off or to a replica count");
        }
        return fewest;
    }

    /**
     * How many replicas must acknowledge each write.
     *
     * @return the replicas; 0 when no {@code WAIT} runs
     */
    public int replicas() {
        return replicas;
    }

    @Override
    public List<Object> eval(String sha, String script, List<String> keys, List<String> args) {
        String[] keyArray = keys.toArray(String[]::new);
        String[] argArray = args.toArray(String[]::new);
        // Every store script names keys, and they share a hash tag: the first one picks the node.
        Target target = targets.of(keys.get(0));
        try {
            for (int redirects = 0; ; redirects++) {
                try {
                    List<Object> reply = run(target, sha, script, keyArray, argArray);
                    targets.onSuccess(target);
                    return reply;
                } catch (RedisStoreException e) {
                    // MOVED and ASK: Redis did not run the script, so running it where they point is safe.
                    Optional<Redirect> redirect = Redirect.of(e.getCause());
                    if (redirect.isEmpty() || redirects == MAX_REDIRECTS) {
                        throw e;
                    }
                    target = targets.redirected(redirect.get());
                }
            }
        } catch (RedisStoreException e) {
            handleFailure(target, e.getCause());
            throw e;
        } catch (RedisException e) {
            handleFailure(target, e);
            throw new RedisStoreException("Redis failed: " + e.getMessage(), e);
        }
    }

    private void handleFailure(Target target, Throwable cause) {
        if (isReadOnly(cause)) {
            targets.onReadOnly(target);
        } else if (isTimeout(cause)) {
            targets.onTimeout(target);
        } else if (isConnectionFailure(cause)) {
            targets.onConnectionFailure(target);
        } else if (cause == null || cause instanceof RedisCommandExecutionException) {
            // The server answered (e.g., a non-READONLY error or WAIT with fewer replicas), so earlier timeouts are no
            // longer consecutive.
            targets.onSuccess(target);
        }
    }

    static boolean isReadOnly(Throwable cause) {
        Throwable current = cause;
        for (int depth = 0; current != null && depth < 32; depth++) {
            if (current instanceof RedisReadOnlyException) {
                return true;
            }
            if (current instanceof RedisCommandExecutionException && current.getMessage() != null
                && current.getMessage().startsWith("READONLY")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    static boolean isTimeout(Throwable cause) {
        Throwable current = cause;
        for (int depth = 0; current != null && depth < 32; depth++) {
            if (current instanceof StoreTimeoutException
                || current instanceof TimeoutException
                || current instanceof RedisCommandTimeoutException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    static boolean isConnectionFailure(Throwable cause) {
        Throwable current = cause;
        for (int depth = 0; current != null && depth < 32; depth++) {
            if (current instanceof RedisConnectionException || current instanceof IOException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static void refresh(Runnable refreshTopology) {
        try {
            refreshTopology.run();
        } catch (RuntimeException e) {
            log.debug("Redis Cluster topology refresh failed", e);
        }
    }

    /**
     * The {@code WAIT} timeout, in whole milliseconds rounded up: Redis reads {@code WAIT n 0} as "wait forever", so a
     * positive timeout below 1 ms must not truncate to 0, and no timeout is shortened.
     */
    static long waitMillis(Duration timeout) {
        long millis = timeout.toMillis();
        return timeout.getNano() % 1_000_000 == 0 ? millis : millis + 1;
    }

    /** Runs the script and, with replicas to wait for, its {@code WAIT}, both on the one physical connection of the target. */
    private List<Object> run(Target target, String sha, String script, String[] keys, String[] args) {
        if (replicas == 0) {
            return script(target, sha, script, keys, args, sent -> {
            });
        }
        try (ConnectionWatch watch = ConnectionWatch.on(target.connection())) {
            List<Object> reply = script(target, sha, script, keys, args, watch::sent);
            long acknowledged = await(target.server().waitForReplication(replicas, waitMillis(timeout)), timeout.multipliedBy(2));
            if (watch.lost()) {
                throw new RedisStoreException("The connection to Redis was lost before WAIT " + replicas
                    + " confirmed the write: whether a replica has it is unknown");
            }
            if (acknowledged < replicas) {
                throw new RedisStoreException("The write was acknowledged by " + acknowledged + " of " + replicas + " replicas within " + timeout);
            }
            return reply;
        }
    }

    /**
     * Runs the script by digest, by text on {@code NOSCRIPT}; after {@code ASKING} on a target of an {@code ASK}.
     * {@code sent} gets the reply to come.
     */
    private List<Object> script(Target target, String sha, String script, String[] keys, String[] args, Consumer<RedisFuture<?>> sent) {
        try {
            return asking(target, () -> target.scripts().evalsha(sha, ScriptOutputType.MULTI, keys, args), sent);
        } catch (RedisNoScriptException e) {
            return asking(target, () -> target.scripts().eval(script, ScriptOutputType.MULTI, keys, args), sent);
        }
    }

    private List<Object> asking(Target target, Supplier<RedisFuture<List<Object>>> command, Consumer<RedisFuture<?>> sent) {
        // ASKING holds for the next command of the connection: both are sent before either reply is awaited.
        RedisFuture<String> asking = target.asking() ? target.server().asking() : null;
        RedisFuture<List<Object>> reply = command.get();
        sent.accept(reply);
        if (asking != null) {
            await(asking, timeout);
        }
        return await(reply, timeout);
    }

    private static <T> T await(RedisFuture<T> future, Duration timeout) {
        try {
            return future.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            throw new RedisStoreException("Interrupted waiting for Redis", e);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw RedisStoreException.timeout("Redis did not answer within " + timeout, e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RedisNoScriptException noScript) {
                throw noScript;
            }
            if (cause instanceof RedisCommandTimeoutException) {
                throw RedisStoreException.timeout("Redis did not answer in time: " + cause.getMessage(), cause);
            }
            throw new RedisStoreException("Redis failed: " + cause.getMessage(), cause);
        } catch (RedisCommandTimeoutException e) {
            throw RedisStoreException.timeout("Redis did not answer in time: " + e.getMessage(), e);
        } catch (RedisException e) {
            throw new RedisStoreException("Redis failed: " + e.getMessage(), e);
        }
    }

    /**
     * Where one call runs: the script and its {@code WAIT}, on the same connection.
     *
     * @param connection the connection to one node, watched while {@code WAIT} is pending; null for the routing
     *                   connection of a cluster, which runs no {@code WAIT}
     * @param scripts    runs the script
     * @param server     runs {@code WAIT}, and {@code ASKING}
     * @param asking     whether the script runs after {@code ASKING}: the target of an {@code ASK}
     */
    private record Target(StatefulRedisConnection<String, String> connection, RedisScriptingAsyncCommands<String, String> scripts,
                          RedisClusterAsyncCommands<String, String> server, boolean asking) {
        static Target on(StatefulRedisConnection<String, String> connection, boolean asking) {
            return new Target(connection, connection.async(), connection.async(), asking);
        }
    }

    /**
     * Tells whether a connection was lost between the reply of a script and the one of its {@code WAIT}. After a drop
     * Lettuce connects again and replays what was pending, {@code WAIT} included. {@code WAIT} looks at the offset its own
     * connection left on the server it is connected to. After a failover that is another server, which may never have had
     * the write. On the same primary Redis 7.2 and later look at the last write of the connection, and the new one has none:
     * it is answered at once. Before 7.2 the handshake sets the offset, so there {@code WAIT} still waits for the write; which
     * of these it was is not to be seen here, so no such answer counts.
     *
     * <p>Lettuce reports the disconnect before it schedules the reconnect, so {@link #lost} knows of it before a replayed
     * {@code WAIT} is answered. A cluster node connection that is closed hands what it buffered to the cluster connection,
     * which sends it to another one, maybe before the event: {@code isOpen} is false by then.
     *
     * <p>A drop before the script was answered does not count, such as the one of an idle connection that the client
     * notices when it sends the script: the script is sent again, writes again, and its {@code WAIT} runs on the
     * connection that answered it.
     */
    private static final class ConnectionWatch implements RedisConnectionStateListener, AutoCloseable {
        private final StatefulRedisConnection<String, String> connection;
        private volatile boolean disconnected;

        private ConnectionWatch(StatefulRedisConnection<String, String> connection) {
            this.connection = connection;
        }

        static ConnectionWatch on(StatefulRedisConnection<String, String> connection) {
            ConnectionWatch watch = new ConnectionWatch(connection);
            connection.addListener(watch);
            return watch;
        }

        /** Forgets the drops before the reply of {@code script}; to be called right after it was sent. */
        void sent(RedisFuture<?> script) {
            Thread caller = Thread.currentThread();
            script.thenAccept(reply -> {
                // The event loop that read the reply runs this, and reports a later drop of the connection only after it. The
                // calling thread runs it when the reply was there already: a drop may have followed it, so all of them count.
                if (Thread.currentThread() != caller) {
                    disconnected = false;
                }
            });
        }

        @Override
        public void onRedisDisconnected(RedisChannelHandler<?, ?> handler) {
            disconnected = true;
        }

        boolean lost() {
            return disconnected || !connection.isOpen();
        }

        @Override
        public void close() {
            connection.removeListener(this);
        }
    }

    /**
     * A store-managed standalone or Sentinel connection that closes and lazily replaces itself on {@code READONLY}
     * replies, consecutive command timeouts, or connection failures so Lettuce re-resolves the endpoint or queries
     * Sentinel for the new primary. Closing a replaced connection immediately marks it closed and disables its
     * watchdog, preserving {@link ConnectionWatch} semantics for any in-flight {@code WAIT}.
     */
    static final class ManagedConnection implements AutoCloseable {
        private final Supplier<StatefulRedisConnection<String, String>> connect;
        private final Duration timeout;
        private final int replicas;
        private final int timeoutThreshold;
        private final ReentrantLock connectLock = new ReentrantLock();
        private final Object stateLock = new Object();
        private volatile StatefulRedisConnection<String, String> current;
        private final AtomicInteger consecutiveTimeouts = new AtomicInteger();
        private volatile boolean closed;

        ManagedConnection(StatefulRedisConnection<String, String> initial, Supplier<StatefulRedisConnection<String, String>> connect,
                          Duration timeout, int replicas) {
            this(initial, connect, timeout, replicas, CONSECUTIVE_TIMEOUT_THRESHOLD);
        }

        ManagedConnection(StatefulRedisConnection<String, String> initial, Supplier<StatefulRedisConnection<String, String>> connect,
                          Duration timeout, int replicas, int timeoutThreshold) {
            Objects.requireNonNull(initial, "initial");
            this.connect = Objects.requireNonNull(connect, "connect");
            this.timeout = Objects.requireNonNull(timeout, "timeout");
            if (timeout.isNegative() || timeout.isZero()) {
                throw new IllegalArgumentException("timeout must be positive: " + timeout);
            }
            if (replicas < 0) {
                throw new IllegalArgumentException("replicas must not be negative: " + replicas);
            }
            if (timeoutThreshold < 1) {
                throw new IllegalArgumentException("timeoutThreshold must be positive: " + timeoutThreshold);
            }
            validateConnection(initial, replicas);
            this.replicas = replicas;
            this.timeoutThreshold = timeoutThreshold;
            this.current = initial;
        }

        StatefulRedisConnection<String, String> acquire() {
            StatefulRedisConnection<String, String> connection = current;
            if (connection != null && !closed) {
                return connection;
            }
            if (closed) {
                throw new RedisStoreException("Redis store is closed");
            }
            boolean locked;
            try {
                locked = connectLock.tryLock(timeout.toNanos(), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RedisStoreException("Interrupted waiting to reconnect to Redis", e);
            }
            if (!locked) {
                throw RedisStoreException.timeout("Timed out waiting to reconnect to Redis within " + timeout,
                    new TimeoutException("Timed out waiting to reconnect to Redis within " + timeout));
            }
            try {
                if (closed) {
                    throw new RedisStoreException("Redis store is closed");
                }
                connection = current;
                if (connection != null) {
                    return connection;
                }
                StatefulRedisConnection<String, String> opened;
                try {
                    opened = connect.get();
                } catch (RedisCommandTimeoutException e) {
                    throw RedisStoreException.timeout("Redis did not answer in time: " + e.getMessage(), e);
                } catch (RedisException e) {
                    throw new RedisStoreException("Redis failed: " + e.getMessage(), e);
                }
                if (opened == null) {
                    throw new RedisStoreException("Redis client returned no connection");
                }
                try {
                    validateConnection(opened, replicas);
                } catch (RuntimeException e) {
                    closeAsyncQuietly(opened);
                    throw e;
                }
                boolean accepted = false;
                synchronized (stateLock) {
                    if (!closed) {
                        consecutiveTimeouts.set(0);
                        current = opened;
                        accepted = true;
                    }
                }
                if (!accepted) {
                    closeAsyncQuietly(opened);
                    throw new RedisStoreException("Redis store is closed");
                }
                return opened;
            } finally {
                connectLock.unlock();
            }
        }

        void onSuccess(StatefulRedisConnection<String, String> connection) {
            if (consecutiveTimeouts.get() != 0 && current == connection) {
                synchronized (stateLock) {
                    if (current == connection) {
                        consecutiveTimeouts.set(0);
                    }
                }
            }
        }

        void onTimeout(StatefulRedisConnection<String, String> failed) {
            StatefulRedisConnection<String, String> toClose;
            int count;
            synchronized (stateLock) {
                if (closed || current != failed) {
                    return;
                }
                count = consecutiveTimeouts.incrementAndGet();
                if (count < timeoutThreshold) {
                    return;
                }
                current = null;
                consecutiveTimeouts.set(0);
                toClose = failed;
            }
            log.warn("Resetting Redis connection after {} consecutive timeouts", count);
            closeAsyncQuietly(toClose);
        }

        void reset(StatefulRedisConnection<String, String> failed, String reason) {
            StatefulRedisConnection<String, String> toClose;
            synchronized (stateLock) {
                if (closed || current != failed) {
                    return;
                }
                current = null;
                consecutiveTimeouts.set(0);
                toClose = failed;
            }
            log.warn("Resetting Redis connection after {}", reason);
            closeAsyncQuietly(toClose);
        }

        @Override
        public void close() {
            StatefulRedisConnection<String, String> toClose;
            synchronized (stateLock) {
                closed = true;
                toClose = current;
                current = null;
                consecutiveTimeouts.set(0);
            }
            if (toClose != null) {
                toClose.close();
            }
        }

        private static void closeAsyncQuietly(StatefulRedisConnection<String, String> connection) {
            try {
                CompletableFuture<Void> closing = connection.closeAsync();
                if (closing != null) {
                    closing.whenComplete((ignored, error) -> {
                        if (error != null) {
                            log.debug("Closing reset Redis connection failed", error);
                        }
                    });
                }
            } catch (RuntimeException e) {
                log.debug("Closing reset Redis connection failed", e);
            }
        }
    }

    /** The targets of the calls: by the key's slot, and where a redirect points. */
    private interface Targets {
        Target of(String key);

        Target redirected(Redirect redirect);

        default void onSuccess(Target target) {
        }

        default void onReadOnly(Target target) {
        }

        default void onTimeout(Target target) {
        }

        default void onConnectionFailure(Target target) {
        }

        static Targets fixed(Target target) {
            return new Targets() {
                @Override
                public Target of(String key) {
                    return target;
                }

                @Override
                public Target redirected(Redirect redirect) {
                    throw new RedisStoreException("Redis redirected a call outside a cluster: " + redirect);
                }
            };
        }
    }

    /**
     * A {@code MOVED} or {@code ASK} reply: the node that serves the slot ({@code MOVED slot host:port}), or serves it
     * for this one command while the slot migrates ({@code ASK slot host:port}).
     *
     * @param ask  whether it is an {@code ASK}
     * @param host the node's host
     * @param port the node's port
     */
    record Redirect(boolean ask, String host, int port) {
        static Optional<Redirect> of(Throwable error) {
            if (!(error instanceof RedisCommandExecutionException) || error.getMessage() == null) {
                return Optional.empty();
            }
            String[] reply = error.getMessage().trim().split(" ");
            if (reply.length != 3 || !("MOVED".equals(reply[0]) || "ASK".equals(reply[0]))) {
                return Optional.empty();
            }
            int colon = reply[2].lastIndexOf(':');
            if (colon <= 0) {
                return Optional.empty();
            }
            try {
                return Optional.of(new Redirect("ASK".equals(reply[0]), reply[2].substring(0, colon), Integer.parseInt(reply[2].substring(colon + 1))));
            } catch (NumberFormatException e) {
                return Optional.empty();
            }
        }
    }
}
