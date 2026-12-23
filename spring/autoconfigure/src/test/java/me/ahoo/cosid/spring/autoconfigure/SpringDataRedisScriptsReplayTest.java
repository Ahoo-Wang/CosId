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

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import me.ahoo.cosid.store.redis.RedisStoreException;

import io.lettuce.core.AbstractRedisClient;
import io.lettuce.core.ReadFrom;
import io.lettuce.core.RedisChannelHandler;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisConnectionStateListener;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConfiguration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisSentinelConfiguration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.RedisStaticMasterReplicaConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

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
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * {@link SpringDataRedisScripts} on a connection that drops while {@code WAIT} is pending: Lettuce replays the
 * {@code WAIT} on the next connection, which wrote nothing, and its answer must not count as an acknowledgement. Real
 * {@link LettuceConnectionFactory}s, and no Docker: the server is an in-process one that cuts the connections on cue.
 */
class SpringDataRedisScriptsReplayTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(1);
    private final FakePrimary redis = new FakePrimary();
    private LettuceConnectionFactory lettuce;

    @AfterEach
    void close() {
        if (lettuce != null) {
            lettuce.destroy();
        }
        redis.close();
    }

    private LettuceConnectionFactory lettuce(RedisConfiguration configuration, LettuceClientConfiguration client, boolean shared) {
        lettuce = new LettuceConnectionFactory(configuration, client);
        lettuce.setShareNativeConnection(shared);
        lettuce.afterPropertiesSet();
        lettuce.start();
        return lettuce;
    }

    private LettuceConnectionFactory masterReplica() {
        return lettuce(new RedisStaticMasterReplicaConfiguration("127.0.0.1", redis.port()), LettuceClientConfiguration.defaultConfiguration(), true);
    }

    private LettuceConnectionFactory standalone() {
        return lettuce(new RedisStandaloneConfiguration("127.0.0.1", redis.port()), LettuceClientConfiguration.defaultConfiguration(), true);
    }

    /** A factory of the application: not a {@link LettuceConnectionFactory}, but with its connections. */
    private static RedisConnectionFactory wrapped(LettuceConnectionFactory factory) {
        return (RedisConnectionFactory) Proxy.newProxyInstance(SpringDataRedisScriptsReplayTest.class.getClassLoader(),
            new Class<?>[] {RedisConnectionFactory.class}, (proxy, method, args) -> {
                if ("getConnection".equals(method.getName())) {
                    return factory.getConnection();
                }
                throw new UnsupportedOperationException(method.getName());
            });
    }

    private static List<Object> eval(SpringDataRedisScripts scripts) {
        return scripts.eval("sha", "script", List.of("k"), List.of());
    }

    /** Acknowledges a call, fails the one whose WAIT is replayed, and acknowledges the next one. */
    private void failsTheCallWhoseWaitIsReplayed(RedisConnectionFactory factory) {
        SpringDataRedisScripts scripts = new SpringDataRedisScripts(factory, TIMEOUT, "1");
        assertEquals(List.of("written", 1L), eval(scripts));
        redis.atWait(() -> false);
        RedisStoreException lost = assertThrows(RedisStoreException.class, () -> eval(scripts));
        assertThat(lost.getMessage(), containsString("The connection to Redis was lost before WAIT 1 confirmed the write"));
        assertEquals(List.of("WAIT after a write", "WAIT without a write"), redis.waits(), "the server did answer the replay");
        assertEquals(List.of("written", 3L), eval(scripts));
    }

    @Test
    void aStaticMasterReplicaFactory() {
        failsTheCallWhoseWaitIsReplayed(masterReplica());
    }

    @Test
    void aStandaloneFactory() {
        failsTheCallWhoseWaitIsReplayed(standalone());
    }

    @Test
    void aLettuceConnectionOfAnotherFactory() {
        failsTheCallWhoseWaitIsReplayed(wrapped(standalone()));
    }

    // As Lettuce does with the connections that looked up the master/replica topology, maybe while the first call runs.
    @Test
    void aConnectionThatLettuceClosesItselfDoesNotFailTheCall() {
        SpringDataRedisScripts scripts = new SpringDataRedisScripts(masterReplica(), TIMEOUT, "1");
        RedisClient client = (RedisClient) lettuce.getRequiredNativeClient();
        StatefulRedisConnection<String, String> other = client.connect(RedisURI.create("127.0.0.1", redis.port()));
        redis.atWait(() -> {
            CountDownLatch closed = new CountDownLatch(1);
            client.addListener(new RedisConnectionStateListener() {
                @Override
                public void onRedisDisconnected(RedisChannelHandler<?, ?> connection) {
                    closed.countDown();
                }
            });
            other.close();
            assertTrue(closed.await(10, TimeUnit.SECONDS));
            return true;
        });
        assertEquals(List.of("written", 1L), eval(scripts));
        assertEquals(List.of("WAIT after a write"), redis.waits());
    }

    // The client is the application's and lives as long as it does: a listener left by each call would pile up.
    @Test
    void aCallLeavesNoListenerOnTheClient() {
        Set<RedisConnectionStateListener> listeners = ConcurrentHashMap.newKeySet();
        lettuce = new LettuceConnectionFactory(new RedisStaticMasterReplicaConfiguration("127.0.0.1", redis.port())) {
            @Override
            protected AbstractRedisClient createClient() {
                return new RedisClient() {
                    @Override
                    public void addListener(RedisConnectionStateListener listener) {
                        listeners.add(listener);
                        super.addListener(listener);
                    }

                    @Override
                    public void removeListener(RedisConnectionStateListener listener) {
                        listeners.remove(listener);
                        super.removeListener(listener);
                    }
                };
            }
        };
        lettuce.afterPropertiesSet();
        lettuce.start();
        SpringDataRedisScripts scripts = new SpringDataRedisScripts(lettuce, TIMEOUT, "1");
        List<Integer> during = new ArrayList<>();
        redis.atWait(() -> during.add(listeners.size()));
        assertEquals(List.of("written", 1L), eval(scripts));
        assertEquals(Set.of(), listeners);
        redis.atWait(() -> !during.add(listeners.size()));
        assertThrows(RedisStoreException.class, () -> eval(scripts));
        assertEquals(Set.of(), listeners, "after a failure too");
        assertEquals(List.of(1, 1), during);
    }

    // Its node connections tell nobody but their client that they were lost, and that client is out of reach.
    @Test
    void aMasterReplicaConnectionOfAnotherFactoryCannotWait() {
        RedisConnectionFactory factory = wrapped(masterReplica());
        assertCannotWait(factory);
        assertEquals(List.of("written", 1L), eval(new SpringDataRedisScripts(factory, TIMEOUT, "off")));
    }

    // Sentinel moves its writes to the new primary between two commands, without a disconnect.
    @Test
    void aSentinelFactoryThatReadsFromReplicasCannotWait() {
        // Without a shared connection the factory connects at the first command, so this needs no Sentinel.
        RedisSentinelConfiguration sentinel = new RedisSentinelConfiguration("primary", Set.of("127.0.0.1:" + redis.port()));
        assertCannotWait(lettuce(sentinel, LettuceClientConfiguration.builder().readFrom(ReadFrom.REPLICA_PREFERRED).build(), false));
    }

    private void assertCannotWait(RedisConnectionFactory factory) {
        RedisStoreException refused = assertThrows(RedisStoreException.class, () -> eval(new SpringDataRedisScripts(factory, TIMEOUT, "1")));
        assertThat(refused.getMessage(), containsString("Give the store a Lettuce RedisClient to the primary"));
        assertThat(refused.getMessage(), containsString("or set wait: off"));
        assertEquals(0, redis.writes(), "refused before the script ran");
    }

    /**
     * A primary (RESP2) with a replica that follows it. As in Redis 7.2 and later, {@code WAIT} counts the replicas that have
     * the writes of its own connection: a connection that wrote nothing is answered at once.
     */
    private static final class FakePrimary implements AutoCloseable {
        private final ServerSocket server;
        private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
        private final List<String> waits = new ArrayList<>();
        private Callable<Boolean> atWait;
        private int writes;

        FakePrimary() {
            try {
                server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        Socket client = server.accept();
                        clients.add(client);
                        Thread.ofVirtual().start(() -> serve(client));
                    }
                } catch (IOException closed) {
                    // the server was closed
                }
            });
        }

        int port() {
            return server.getLocalPort();
        }

        /** Runs {@code then} at the next {@code WAIT}: false leaves it without an answer and cuts the connections. */
        synchronized void atWait(Callable<Boolean> then) {
            atWait = then;
        }

        synchronized List<String> waits() {
            return List.copyOf(waits);
        }

        synchronized int writes() {
            return writes;
        }

        @Override
        public void close() {
            try {
                server.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } finally {
                cut();
            }
        }

        private void cut() {
            for (Socket client : List.copyOf(clients)) {
                clients.remove(client);
                try {
                    client.close();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }

        private void serve(Socket client) {
            boolean wrote = false;
            try (client) {
                DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream()));
                OutputStream out = client.getOutputStream();
                while (true) {
                    String[] command = new String[number(in)];
                    for (int i = 0; i < command.length; i++) {
                        command[i] = new String(in.readNBytes(number(in)), StandardCharsets.UTF_8);
                        in.skipNBytes(2);
                    }
                    String name = command[0].toUpperCase(Locale.ROOT);
                    String reply = reply(name, wrote);
                    if (reply == null) {
                        cut();
                        return;
                    }
                    wrote |= "EVALSHA".equals(name);
                    out.write(reply.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            } catch (IOException gone) {
                // the client left, or was cut
            } catch (Exception e) {
                throw new IllegalStateException(e);
            } finally {
                clients.remove(client);
            }
        }

        /** The number after the type byte of a RESP line. */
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

        /** The reply, null to cut the connections instead. */
        private synchronized String reply(String command, boolean wrote) throws Exception {
            return switch (command) {
                // Lettuce goes on in RESP2.
                case "HELLO" -> "-ERR unknown command 'HELLO'\r\n";
                case "PING" -> "+PONG\r\n";
                case "ROLE" -> "*3\r\n$6\r\nmaster\r\n:0\r\n*0\r\n";
                case "EVALSHA" -> "*2\r\n$7\r\nwritten\r\n:" + ++writes + "\r\n";
                case "WAIT" -> {
                    Callable<Boolean> then = atWait;
                    atWait = null;
                    if (then != null && !then.call()) {
                        yield null;
                    }
                    waits.add(wrote ? "WAIT after a write" : "WAIT without a write");
                    yield ":1\r\n";
                }
                default -> "+OK\r\n";
            };
        }
    }
}
