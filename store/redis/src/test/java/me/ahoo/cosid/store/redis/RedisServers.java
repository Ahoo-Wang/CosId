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

import me.ahoo.cosid.store.Store;
import me.ahoo.cosid.store.StoreConfig;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.cluster.RedisClusterClient;
import io.lettuce.core.internal.HostAndPort;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DnsResolvers;
import io.lettuce.core.resource.MappingSocketAddressResolver;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Redis servers of the tests, started once per test JVM and left to Testcontainers to remove: standalone
 * ({@code COSID_TEST_REDIS_URI} when set, AGENTS.md), a primary with one replica, and a three-primary Redis Cluster.
 */
final class RedisServers {
    static final DockerImageName IMAGE = DockerImageName.parse(System.getProperty("cosid.test.redis.image", "redis:8.10-alpine"));
    static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final int PORT = 6379;
    private static final List<Integer> CLUSTER_PORTS = List.of(7000, 7001, 7002);
    /** {@code slave0:ip=…,port=…,state=online,offset=…,lag=…} of {@code INFO replication} on the primary. */
    private static final Pattern REPLICA = Pattern.compile("slave0:.*?state=(\\w+),offset=(\\d+)");
    private static final Pattern PRIMARY_OFFSET = Pattern.compile("master_repl_offset:(\\d+)");

    private static String standaloneUri;
    private static RedisClient standalone;
    private static RedisClusterClient cluster;
    private static Replicated replicated;

    private RedisServers() {
    }

    /** The URI of the standalone server. */
    static synchronized String standaloneUri() {
        if (standaloneUri == null) {
            String uri = System.getenv("COSID_TEST_REDIS_URI");
            if (uri == null || uri.isBlank()) {
                GenericContainer<?> redis = new GenericContainer<>(IMAGE).withExposedPorts(PORT);
                redis.start();
                uri = "redis://" + redis.getHost() + ":" + redis.getMappedPort(PORT);
            }
            standaloneUri = uri;
        }
        return standaloneUri;
    }

    /** A client on the standalone server, shared by the tests. */
    static synchronized RedisClient standalone() {
        if (standalone == null) {
            standalone = RedisClient.create(RedisURI.create(standaloneUri()));
        }
        return standalone;
    }

    /** A client on a three-primary cluster in one container, its node addresses mapped to the published ports. */
    static synchronized RedisClusterClient cluster() {
        if (cluster == null) {
            cluster = startCluster(CLUSTER_PORTS, 0).client();
        }
        return cluster;
    }

    /**
     * A new three-primary cluster with one replica per primary, in one container, each replica online and caught up.
     * Each call starts its own cluster, so a test may stop its replicas.
     *
     * @return the cluster
     */
    static Cluster clusterWithReplicas() {
        Cluster started = startCluster(List.of(7000, 7001, 7002, 7003, 7004, 7005), 1);
        started.awaitReplicasInSync();
        return started;
    }

    /** A cluster on {@code ports} in one container, its node addresses mapped to the published ports. */
    private static Cluster startCluster(List<Integer> ports, int replicasPerPrimary) {
        StringBuilder script = new StringBuilder();
        for (int port : ports) {
            script.append("redis-server --port ").append(port).append(" --cluster-enabled yes --cluster-config-file nodes-").append(port)
                .append(".conf --save '' --appendonly no --repl-diskless-sync-delay 0 --daemonize yes && ");
        }
        script.append("sleep 1 && redis-cli --cluster create");
        ports.forEach(port -> script.append(" 127.0.0.1:").append(port));
        script.append(" --cluster-replicas ").append(replicasPerPrimary).append(" --cluster-yes && tail -f /dev/null");
        GenericContainer<?> redis = new GenericContainer<>(IMAGE)
            .withExposedPorts(ports.toArray(Integer[]::new))
            .withCommand("sh", "-c", script.toString())
            .waitingFor(Wait.forLogMessage(".*All 16384 slots covered.*", 1).withStartupTimeout(Duration.ofMinutes(2)));
        redis.start();
        String host = redis.getHost();
        Map<Integer, Integer> mapped = new HashMap<>();
        ports.forEach(port -> mapped.put(port, redis.getMappedPort(port)));
        MappingSocketAddressResolver resolver = MappingSocketAddressResolver.create(DnsResolvers.UNRESOLVED, address ->
            mapped.containsKey(address.getPort()) ? HostAndPort.of(host, mapped.get(address.getPort())) : address);
        ClientResources resources = ClientResources.builder().socketAddressResolver(resolver).build();
        Map<Integer, RedisClient> nodes = new HashMap<>();
        mapped.forEach((port, published) -> nodes.put(port, RedisClient.create(RedisURI.create("redis://" + host + ":" + published))));
        return new Cluster(redis, RedisClusterClient.create(resources, RedisURI.create("redis://127.0.0.1:" + ports.get(0))), nodes);
    }

    /** A primary with one replica shared by the contract tests, which never break it. */
    static synchronized Replicated sharedReplicated() {
        if (replicated == null) {
            replicated = replicated();
        }
        return replicated;
    }

    /**
     * A new primary with one replica, connected and in sync, {@code primary} and {@code replica} on their network. Each
     * call starts its own pair, so a test may break it.
     *
     * @return the pair
     */
    static Replicated replicated() {
        Network network = Network.newNetwork();
        GenericContainer<?> primary = new GenericContainer<>(IMAGE).withExposedPorts(PORT).withNetwork(network).withNetworkAliases("primary")
            .withCommand("redis-server", "--repl-diskless-sync-delay", "0");
        primary.start();
        GenericContainer<?> replica = new GenericContainer<>(IMAGE).withExposedPorts(PORT).withNetwork(network).withNetworkAliases("replica")
            .withCommand("redis-server", "--replicaof", "primary", String.valueOf(PORT));
        replica.start();
        Replicated replicated = new Replicated(primary, replica,
            RedisClient.create(RedisURI.create("redis://" + primary.getHost() + ":" + primary.getMappedPort(PORT))),
            RedisClient.create(RedisURI.create("redis://" + replica.getHost() + ":" + replica.getMappedPort(PORT))));
        replicated.awaitInSync();
        return replicated;
    }

    static Store open(Object client, Map<String, Object> options) {
        return new RedisStoreProvider().open(StoreConfig.builder("test", RedisStoreProvider.TYPE)
            .timeout(TIMEOUT)
            .options(options)
            .client(client)
            .build());
    }

    /** A primary with one replica. */
    record Replicated(GenericContainer<?> primaryContainer, GenericContainer<?> replicaContainer, RedisClient primary, RedisClient replica) {
        /**
         * Waits until the replica acknowledges writes: it is {@code state=online} (through its first sync), its offset
         * has caught up with the primary's, and a probe write on the primary is acknowledged by {@code WAIT 1}.
         */
        void awaitInSync() {
            long deadline = System.nanoTime() + Duration.ofMinutes(1).toNanos();
            try (StatefulRedisConnection<String, String> connection = primary.connect()) {
                while (!acknowledges(connection)) {
                    if (System.nanoTime() > deadline) {
                        throw new AssertionError("The replica did not get in sync: " + connection.sync().info("replication"));
                    }
                    Thread.sleep(100);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }

        private static boolean acknowledges(StatefulRedisConnection<String, String> connection) {
            String info = connection.sync().info("replication");
            Matcher replica = REPLICA.matcher(info);
            Matcher primaryOffset = PRIMARY_OFFSET.matcher(info);
            if (!replica.find() || !"online".equals(replica.group(1)) || !primaryOffset.find()
                || Long.parseLong(replica.group(2)) < Long.parseLong(primaryOffset.group(1))) {
                return false;
            }
            connection.sync().set("cosid-test:sync", UUID.randomUUID().toString());
            return connection.sync().waitForReplication(1, 1000) >= 1;
        }

        void stop() {
            primary.shutdown();
            replica.shutdown();
            replicaContainer.stop();
            primaryContainer.stop();
        }
    }

    /**
     * A cluster in one container.
     *
     * @param container the container running every node
     * @param client    a cluster client, node addresses mapped
     * @param nodes     a standalone client per node, by the node's port in the container
     */
    record Cluster(GenericContainer<?> container, RedisClusterClient client, Map<Integer, RedisClient> nodes) {
        /** The ports of the replica nodes. */
        List<Integer> replicaPorts() {
            return nodes.entrySet().stream().filter(node -> role(node.getValue()).equals("slave")).map(Map.Entry::getKey).sorted().toList();
        }

        private static String role(RedisClient node) {
            try (StatefulRedisConnection<String, String> connection = node.connect()) {
                return connection.sync().info("replication").replaceAll("(?s).*role:(\\w+).*", "$1");
            }
        }

        /** Waits until every primary's replica is online with its offset caught up. */
        void awaitReplicasInSync() {
            long deadline = System.nanoTime() + Duration.ofMinutes(1).toNanos();
            for (RedisClient node : nodes.values()) {
                if (!role(node).equals("master")) {
                    continue;
                }
                try (StatefulRedisConnection<String, String> connection = node.connect()) {
                    while (!caughtUp(connection.sync().info("replication"))) {
                        if (System.nanoTime() > deadline) {
                            throw new AssertionError("The replicas did not get in sync: " + connection.sync().info("replication"));
                        }
                        Thread.sleep(100);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }
        }

        /** The process ids of the replica nodes, from {@code INFO server}; read before freezing them. */
        List<String> replicaPids() {
            return replicaPorts().stream().map(port -> {
                try (StatefulRedisConnection<String, String> connection = nodes.get(port).connect()) {
                    return connection.sync().info("server").replaceAll("(?s).*process_id:(\\d+).*", "$1");
                }
            }).toList();
        }

        /** Sends {@code signal} to the processes: {@code STOP} freezes a replica, so it acknowledges nothing; {@code CONT} thaws it. */
        void signal(String signal, List<String> pids) {
            try {
                List<String> command = new ArrayList<>(List.of("kill", "-" + signal));
                command.addAll(pids);
                var result = container.execInContainer(command.toArray(String[]::new));
                if (result.getExitCode() != 0) {
                    throw new AssertionError("kill -" + signal + " " + pids + " failed: " + result.getStderr());
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }

        void stop() {
            client.shutdown();
            nodes.values().forEach(RedisClient::shutdown);
            container.stop();
        }
    }

    private static boolean caughtUp(String info) {
        Matcher replica = REPLICA.matcher(info);
        Matcher primaryOffset = PRIMARY_OFFSET.matcher(info);
        return replica.find() && "online".equals(replica.group(1)) && primaryOffset.find()
            && Long.parseLong(replica.group(2)) >= Long.parseLong(primaryOffset.group(1));
    }
}
