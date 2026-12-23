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

import io.lettuce.core.RedisChannelHandler;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisConnectionStateListener;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanIterator;
import io.lettuce.core.StaticCredentialsProvider;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.cluster.RedisClusterClient;
import io.lettuce.core.cluster.SlotHash;
import io.lettuce.core.cluster.api.StatefulRedisClusterConnection;
import io.lettuce.core.cluster.api.sync.RedisClusterCommands;
import io.lettuce.core.cluster.models.partitions.RedisClusterNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * One Lettuce connection of the migration, standalone or Redis Cluster ({@code cluster=true}), shared by the 4.x
 * reader and the 5.0 target.
 */
public final class RedisConnection implements AutoCloseable {
    /** How long a write waits for a replica to acknowledge it ({@link #replicated}). */
    public static final Duration WAIT_TIMEOUT = Duration.ofSeconds(5);
    private final AutoCloseable client;
    private final AutoCloseable connection;
    private final RedisClusterCommands<String, String> commands;
    private final boolean cluster;
    private final Function<String, StatefulRedisConnection<String, String>> nodeOf;

    RedisConnection(AutoCloseable client, AutoCloseable connection, RedisClusterCommands<String, String> commands, boolean cluster,
                            Function<String, StatefulRedisConnection<String, String>> nodeOf) {
        this.client = client;
        this.connection = connection;
        this.commands = commands;
        this.cluster = cluster;
        this.nodeOf = nodeOf;
    }

    /**
     * Connects to the location.
     *
     * @param location a {@code redis://} location
     * @return the connection
     */
    public static RedisConnection open(StoreLocation location) {
        RedisURI uri = RedisURI.create(location.url());
        if (location.option("password") != null) {
            uri.setCredentialsProvider(new StaticCredentialsProvider(location.user(), location.option("password").toCharArray()));
        }
        if (Boolean.parseBoolean(location.option("cluster"))) {
            RedisClusterClient client = RedisClusterClient.create(uri);
            try {
                StatefulRedisClusterConnection<String, String> connection = client.connect();
                // A cluster write goes over the connection to the primary of the key's slot, which WAIT must use too.
                return new RedisConnection(client::shutdown, connection, connection.sync(), true, key -> clusterNode(connection, key));
            } catch (RuntimeException e) {
                client.shutdown();
                throw e;
            }
        }
        RedisClient client = RedisClient.create(uri);
        try {
            StatefulRedisConnection<String, String> connection = client.connect();
            return new RedisConnection(client::shutdown, connection, connection.sync(), false, key -> connection);
        } catch (RuntimeException e) {
            client.shutdown();
            throw e;
        }
    }

    /** Resolves the primary node connection for {@code key} in a Redis Cluster. */
    static StatefulRedisConnection<String, String> clusterNode(StatefulRedisClusterConnection<String, String> connection, String key) {
        RedisClusterNode node = connection.getPartitions().getPartitionBySlot(SlotHash.getSlot(key));
        if (node == null) {
            throw new IllegalStateException("No Redis Cluster node serves the key " + key);
        }
        return connection.getConnection(node.getNodeId());
    }

    /**
     * The synchronous commands.
     *
     * @return the commands
     */
    public RedisClusterCommands<String, String> commands() {
        return commands;
    }

    /**
     * Whether this is a Redis Cluster connection.
     *
     * @return true for a cluster
     */
    public boolean cluster() {
        return cluster;
    }

    /**
     * Runs a write of {@code key} and waits until a replica holds it ({@code WAIT 1}), as the 5.0 runtime does with
     * {@code wait=auto} (R1-mig-02): a seal or a raise that a failover lost would let 5.0 issue values that 4.x issued.
     * Nothing to wait for when the node has no replica.
     *
     * <p>{@code WAIT} counts the writes of its own physical connection only. So both run on one connection, in a cluster
     * the one to the primary of the key's slot (R2-mig-03), and the write fails when that connection is lost before the
     * {@code WAIT} is answered: Lettuce sends what was pending again on a new connection, maybe to another server, and
     * the answer there says nothing about the write.
     *
     * @param key   the key to write
     * @param rerun what running the step again does with a write that may have been made, for the operator
     * @param write the write, on the commands of the connection to the node of the key
     * @param <T>   the result of the write
     * @return the result of the write
     * @throws IllegalStateException if the node has a replica and none acknowledged within {@link #WAIT_TIMEOUT}, or if
     *                               the connection was lost
     */
    public <T> T replicated(String key, String rerun, Function<RedisCommands<String, String>, T> write) {
        StatefulRedisConnection<String, String> node = nodeOf.apply(key);
        Drops drops = new Drops();
        node.addListener(drops);
        try {
            RedisCommands<String, String> commands = node.sync();
            T result = write.apply(commands);
            boolean replica = connectedReplicas(commands.info("replication")) > 0;
            boolean acknowledged = !replica || commands.waitForReplication(1, WAIT_TIMEOUT.toMillis()) > 0;
            if (drops.seen || !node.isOpen()) {
                throw new IllegalStateException("The connection to Redis was lost during the write of [" + key + "]: whether it was made, and whether a"
                    + " replica has it, is unknown, and the migration stops; check Redis and run the step again: " + rerun);
            }
            if (!acknowledged) {
                throw new IllegalStateException("The write of [" + key + "] reached no replica within " + WAIT_TIMEOUT
                    + ": the migration stops, since a failover now would lose it; check the replication and run the step again: " + rerun);
            }
            return result;
        } finally {
            node.removeListener(drops);
        }
    }

    /** Sees the connection drop: Lettuce reports it before it schedules the reconnect, so before anything is sent again. */
    private static final class Drops implements RedisConnectionStateListener {
        private volatile boolean seen;

        @Override
        public void onRedisDisconnected(RedisChannelHandler<?, ?> connection) {
            seen = true;
        }
    }

    /**
     * The {@code connected_slaves} of an {@code INFO replication} reply.
     *
     * @param info the reply
     * @return the connected replicas, 0 when the reply has none
     */
    static int connectedReplicas(String info) {
        for (String line : info.split("\\R")) {
            if (line.startsWith("connected_slaves:")) {
                return Integer.parseInt(line.substring("connected_slaves:".length()).trim());
            }
        }
        return 0;
    }

    /**
     * The keys matching a glob pattern, scanned on every node of a cluster.
     *
     * @param pattern the pattern
     * @return the keys
     */
    public List<String> scan(String pattern) {
        List<String> keys = new ArrayList<>();
        ScanIterator<String> iterator = ScanIterator.scan(commands, ScanArgs.Builder.matches(pattern).limit(1000));
        while (iterator.hasNext()) {
            keys.add(iterator.next());
        }
        return keys;
    }

    /**
     * Escapes the glob characters of a literal.
     *
     * @param literal the text
     * @return the text as a pattern matching only itself
     */
    public static String globEscape(String literal) {
        StringBuilder escaped = new StringBuilder(literal.length() + 8);
        for (char c : literal.toCharArray()) {
            if (c == '*' || c == '?' || c == '[' || c == ']' || c == '\\') {
                escaped.append('\\');
            }
            escaped.append(c);
        }
        return escaped.toString();
    }

    @Override
    public void close() {
        try {
            connection.close();
        } catch (Exception e) {
            // closing anyway
        } finally {
            try {
                client.close();
            } catch (Exception e) {
                // shut down anyway
            }
        }
    }
}
