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

package me.ahoo.cosid.spring.autoconfigure;

import me.ahoo.cosid.runtime.StoreSpec;
import me.ahoo.cosid.store.StoreOptions;
import me.ahoo.cosid.store.redis.RedisScripts;
import me.ahoo.cosid.store.redis.RedisStoreException;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStaticMasterReplicaConfiguration;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.util.ClassUtils;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.function.Consumer;

/**
 * {@link RedisScripts} on a Spring Data {@link RedisConnectionFactory} (D6), for a factory without a native Lettuce
 * client, such as a Jedis one; a {@code LettuceConnectionFactory}'s own client is given to the store instead
 * ({@link #clientOf}), which opens a connection of its own on it.
 *
 * <p>Each call takes a connection from the factory, runs the script on it (by digest, by text on {@code NOSCRIPT}) and,
 * with replicas to wait for, runs {@code WAIT replicas timeout} on that same connection: the store relies on it
 * (see {@link RedisScripts}). The option {@code wait} is {@code auto} (default: {@code WAIT 1} when the server has
 * replicas), {@code off} or the replica count. On Redis Cluster the connection that ran the script is not reachable for
 * {@code WAIT}, so a cluster factory needs {@code wait: off}. The factory's own command timeout bounds each command;
 * the store timeout bounds {@code WAIT}.
 *
 * <p>Lettuce replays a pending {@code WAIT} on the connection it opens after a drop, where its answer does not vouch for the write. So a call
 * with a {@code WAIT} on a Lettuce connection fails when the connection was lost before the answer. With a
 * {@code LettuceConnectionFactory}, a static master/replica one included, every connection of its client is watched: a
 * drop of any of them during the call fails it. With another factory the {@code LettuceConnection} itself is. A connection
 * that may change to another one without telling cannot be watched, and the call fails before the script runs: a
 * master/replica connection of another factory, or of a Sentinel factory with a {@code ReadFrom}.
 */
public final class SpringDataRedisScripts implements RedisScripts {
    private static final String LETTUCE_CLIENT = "io.lettuce.core.AbstractRedisClient";
    /** The field of {@code LettuceConnectionFactory} that holds its configuration (CosIdRuntimeHints registers it). */
    static final String CONFIGURATION_FIELD = "configuration";
    private final RedisConnectionFactory factory;
    private final Duration timeout;
    private final String wait;
    private volatile int replicas = -1;

    /**
     * An adapter.
     *
     * @param factory the connection factory
     * @param timeout the {@code WAIT} timeout
     * @param wait    {@code auto}, {@code off} or the replica count
     */
    public SpringDataRedisScripts(RedisConnectionFactory factory, Duration timeout, String wait) {
        this.factory = Objects.requireNonNull(factory, "factory");
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be positive: " + timeout);
        }
        Objects.requireNonNull(wait, "wait");
        this.wait = wait.trim().toLowerCase(Locale.ROOT);
        if (!"auto".equals(this.wait) && !"off".equals(this.wait)) {
            try {
                if (Integer.parseInt(this.wait) < 0) {
                    throw new IllegalArgumentException("wait must not be negative: " + wait);
                }
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("wait must be auto, off or a replica count: " + wait, e);
            }
        }
    }

    /**
     * The client a {@code redis} store gets from a connection factory: the native Lettuce client of a started
     * {@code LettuceConnectionFactory}, an adapter otherwise.
     *
     * @param factory the factory
     * @param store   the store
     * @return the client
     */
    static Object clientOf(RedisConnectionFactory factory, StoreSpec store) {
        // A static master/replica factory's native client has no URI of its own (its nodes live in the factory's
        // connection provider), so the store could not connect on it (#1445): the adapter keeps the factory's topology.
        if (ClassUtils.isPresent(LETTUCE_CLIENT, factory.getClass().getClassLoader())) {
            Object client = LettuceSupport.nativeClient(factory);
            if (client != null) {
                return client;
            }
        }
        return new SpringDataRedisScripts(factory, store.timeout(), String.valueOf(option(store.options(), "wait", "auto")));
    }

    /**
     * An option as the store reads it (#1479): its key compared as {@link StoreOptions} compares keys, without case,
     * {@code -} and {@code _}, so {@code WAIT} is {@code wait}. The runtime reports a key given twice.
     */
    static Object option(Map<String, Object> options, String name, Object fallback) {
        for (Map.Entry<String, Object> option : options.entrySet()) {
            if (StoreOptions.canonical(option.getKey()).equals(name)) {
                return option.getValue();
            }
        }
        return fallback;
    }

    /**
     * Whether the factory is on a {@link RedisStaticMasterReplicaConfiguration}, which it does not tell: its
     * configuration field is read, and a factory whose field cannot be read counts as none (the native client as before).
     */
    static boolean isStaticMasterReplica(RedisConnectionFactory factory) {
        return ClassUtils.isPresent(LETTUCE_CLIENT, factory.getClass().getClassLoader()) && LettuceSupport.isStaticMasterReplica(factory);
    }

    @Override
    public List<Object> eval(String sha, String script, List<String> keys, List<String> args) {
        byte[][] keysAndArgs = new byte[keys.size() + args.size()][];
        int i = 0;
        for (String key : keys) {
            keysAndArgs[i++] = key.getBytes(StandardCharsets.UTF_8);
        }
        for (String arg : args) {
            keysAndArgs[i++] = arg.getBytes(StandardCharsets.UTF_8);
        }
        try (RedisConnection connection = factory.getConnection()) {
            int count = replicas(connection);
            if (count == 0) {
                return run(connection, sha, script, keys.size(), keysAndArgs);
            }
            try (ConnectionWatch watch = watch(connection)) {
                List<Object> reply = run(connection, sha, script, keys.size(), keysAndArgs);
                Object acknowledged = waitFor(connection, count);
                if (watch.lost()) {
                    throw new RedisStoreException("The connection to Redis was lost before WAIT " + count
                        + " confirmed the write: whether a replica has it is unknown");
                }
                long acks = acknowledged instanceof Number number ? number.longValue() : Long.parseLong(String.valueOf(acknowledged));
                if (acks < count) {
                    throw new RedisStoreException("WAIT " + count + ": only " + acks + " replicas acknowledged within " + timeout);
                }
                return reply;
            }
        } catch (QueryTimeoutException e) {
            throw RedisStoreException.timeout("Redis did not answer in time: " + e.getMostSpecificCause(), e);
        } catch (DataAccessException e) {
            throw new RedisStoreException("Redis failed: " + e.getMostSpecificCause(), e);
        }
    }

    /** Watches a Lettuce connection until closed; other clients are not watched. */
    private ConnectionWatch watch(RedisConnection connection) {
        return ClassUtils.isPresent(LETTUCE_CLIENT, connection.getClass().getClassLoader()) ? LettuceSupport.watch(factory, connection) : ConnectionWatch.NONE;
    }

    /** {@code WAIT}; a Lettuce connection needs to be told that the reply is an integer. */
    private Object waitFor(RedisConnection connection, int count) {
        byte[] millis = bytes(waitMillis(timeout));
        if (ClassUtils.isPresent(LETTUCE_CLIENT, connection.getClass().getClassLoader())) {
            return LettuceSupport.waitFor(connection, count, millis);
        }
        return connection.execute("WAIT", bytes(count), millis);
    }

    /**
     * The {@code WAIT} timeout, in whole milliseconds rounded up: Redis reads {@code WAIT n 0} as "wait forever", so a
     * positive timeout below 1 ms must not truncate to 0, and no timeout is shortened.
     */
    static long waitMillis(Duration timeout) {
        long millis = timeout.toMillis();
        return timeout.getNano() % 1_000_000 == 0 ? millis : millis + 1;
    }

    private static List<Object> run(RedisConnection connection, String sha, String script, int keys, byte[][] keysAndArgs) {
        Object reply;
        try {
            reply = connection.scriptingCommands().evalSha(sha, ReturnType.MULTI, keys, keysAndArgs);
        } catch (DataAccessException e) {
            if (!isNoScript(e)) {
                throw e;
            }
            reply = connection.scriptingCommands().eval(script.getBytes(StandardCharsets.UTF_8), ReturnType.MULTI, keys, keysAndArgs);
        }
        if (!(reply instanceof List<?> items)) {
            throw new RedisStoreException("The script returned no multi-bulk reply: " + reply);
        }
        List<Object> values = new ArrayList<>(items.size());
        for (Object item : items) {
            values.add(item instanceof byte[] text ? new String(text, StandardCharsets.UTF_8) : item);
        }
        return values;
    }

    private static boolean isNoScript(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current.getMessage() != null && current.getMessage().contains("NOSCRIPT")) {
                return true;
            }
        }
        return false;
    }

    /** The replicas {@code WAIT} waits for, resolved on first use: {@code auto} reads {@code INFO replication}. */
    private int replicas(RedisConnection connection) {
        int current = replicas;
        if (current >= 0) {
            return current;
        }
        current = switch (wait) {
            case "off" -> 0;
            case "auto" -> Math.min(1, connectedReplicas(connection));
            default -> Integer.parseInt(wait);
        };
        if (current > 0 && connection instanceof RedisClusterConnection) {
            throw new RedisStoreException("WAIT does not reach the node that ran the script through a Spring Data Redis cluster connection:"
                + " give the store a Lettuce RedisClusterClient, or set wait: off");
        }
        replicas = current;
        return current;
    }

    private static int connectedReplicas(RedisConnection connection) {
        if (connection instanceof RedisClusterConnection) {
            // A cluster needs wait: off (see replicas); its topology is not read here.
            return 1;
        }
        Properties info = connection.serverCommands().info("replication");
        String connected = info == null ? null : info.getProperty("connected_slaves");
        return connected == null ? 0 : Integer.parseInt(connected.trim());
    }

    private static byte[] bytes(long value) {
        return Long.toString(value).getBytes(StandardCharsets.US_ASCII);
    }

    /** Whether the connection was lost since the watch began: {@code WAIT} may then have run on another one than the script. */
    private interface ConnectionWatch extends AutoCloseable {
        ConnectionWatch NONE = () -> false;

        boolean lost();

        @Override
        default void close() {
        }
    }

    /** Loads Lettuce types only once Lettuce is known to be present on the classpath. */
    private static final class LettuceSupport {
        static Object nativeClient(RedisConnectionFactory factory) {
            if (factory instanceof org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory lettuce
                && lettuce.isRunning() && !isStaticMasterReplica(lettuce)) {
                return lettuce.getNativeClient();
            }
            return null;
        }

        static boolean isStaticMasterReplica(RedisConnectionFactory factory) {
            if (!(factory instanceof org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory)) {
                return false;
            }
            Field field = ReflectionUtils.findField(org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory.class, CONFIGURATION_FIELD);
            if (field == null) {
                return false;
            }
            try {
                ReflectionUtils.makeAccessible(field);
                return ReflectionUtils.getField(field, factory) instanceof RedisStaticMasterReplicaConfiguration;
            } catch (RuntimeException inaccessible) {
                return false;
            }
        }

        static ConnectionWatch watch(RedisConnectionFactory factory, RedisConnection connection) {
            if (!(connection instanceof org.springframework.data.redis.connection.lettuce.LettuceConnection lettuce)) {
                return ConnectionWatch.NONE;
            }
            if (factory instanceof org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory lettuceFactory) {
                // With a ReadFrom, Sentinel's topology updates move the writes to the new primary between two commands, and nothing disconnects.
                if (lettuceFactory.getSentinelConfiguration() == null || lettuceFactory.getClientConfiguration().getReadFrom().isEmpty()) {
                    // The client hears of every connection it made; a master/replica connection hears nothing of those it runs on.
                    io.lettuce.core.AbstractRedisClient client = lettuceFactory.getRequiredNativeClient();
                    LettuceWatch watch = new LettuceWatch(client::removeListener);
                    client.addListener(watch);
                    return watch;
                }
            } else if (lettuce.getNativeConnection() instanceof io.lettuce.core.AbstractRedisAsyncCommands<?, ?> commands
                && commands.getConnection() instanceof io.lettuce.core.api.StatefulRedisConnection<?, ?> physical
                && !(physical instanceof io.lettuce.core.masterreplica.StatefulRedisMasterReplicaConnection)) {
                LettuceWatch watch = new LettuceWatch(physical::removeListener);
                physical.addListener(watch);
                return watch;
            }
            throw new RedisStoreException("WAIT cannot be trusted here: " + factory.getClass().getName() + " gives a Lettuce connection that may change to"
                + " another one without telling. Give the store a Lettuce RedisClient to the primary (through Sentinel if you use it), or set wait: off");
        }

        static Object waitFor(RedisConnection connection, int count, byte[] millis) {
            if (connection instanceof org.springframework.data.redis.connection.lettuce.LettuceConnection lettuce) {
                return lettuce.execute("WAIT", new io.lettuce.core.output.IntegerOutput<>(io.lettuce.core.codec.ByteArrayCodec.INSTANCE),
                    bytes(count), millis);
            }
            return connection.execute("WAIT", bytes(count), millis);
        }

        /**
         * Lettuce reports a disconnect before it schedules the reconnect, so {@link #lost} knows of it before a replayed
         * {@code WAIT} is answered. A connect does not count: the script and the {@code WAIT} of a call that begins while
         * disconnected both run on the connection opened next.
         */
        private static final class LettuceWatch implements io.lettuce.core.RedisConnectionStateListener, ConnectionWatch {
            private final Consumer<io.lettuce.core.RedisConnectionStateListener> remove;
            private volatile boolean disconnected;

            private LettuceWatch(Consumer<io.lettuce.core.RedisConnectionStateListener> remove) {
                this.remove = remove;
            }

            @Override
            public void onRedisDisconnected(io.lettuce.core.RedisChannelHandler<?, ?> connection) {
                // Lettuce cancels what is pending on a connection it closes itself and replays nothing, so that does not count:
                // it closes the ones that only looked up the master/replica topology while the first call may run already.
                if (!connection.isClosed()) {
                    disconnected = true;
                }
            }

            @Override
            public boolean lost() {
                return disconnected;
            }

            @Override
            public void close() {
                remove.accept(this);
            }
        }
    }
}
