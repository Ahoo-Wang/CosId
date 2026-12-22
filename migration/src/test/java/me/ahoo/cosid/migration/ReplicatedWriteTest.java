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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import me.ahoo.cosid.migration.source.RedisSource;
import me.ahoo.cosid.migration.source.SourceReader;
import me.ahoo.cosid.migration.target.RangeState;
import me.ahoo.cosid.migration.target.RedisTarget;
import me.ahoo.cosid.migration.target.TargetAdmin;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Redis writes of the migration when the connection drops before a replica has them: the answers Lettuce gets on the
 * next connection say nothing about the write, so the step fails, and a rerun does not take the write for replicated
 * either. No Docker: the server is an in-process one that cuts the connections on cue.
 */
class ReplicatedWriteTest {
    private static final long GAP = 1L << 40;
    private final FakePrimary redis = new FakePrimary();

    @AfterEach
    void close() {
        redis.close();
    }

    private StoreLocation location() {
        return StoreLocation.parse("redis://127.0.0.1:" + redis.port(), Map.of());
    }

    /** One run of the tool: a connection of its own. */
    private long seal() {
        try (SourceReader source = new RedisSource(location())) {
            return source.seal("shop", "order", GAP);
        }
    }

    private RangeState raise() {
        try (TargetAdmin target = new RedisTarget(location())) {
            return target.raise("shop/order", 1001);
        }
    }

    private void prepare() {
        try (TargetAdmin target = new RedisTarget(location())) {
            target.prepare("shop", 4, 1000, 0, 5000);
        }
    }

    private static void assertFails(String message, Executable write) {
        assertThat(assertThrows(IllegalStateException.class, write).getMessage(), containsString(message));
    }

    @Test
    void aSealWhoseWaitIsReplayedFailsAndARerunSealsAboveIt() {
        redis.replicate(false);
        redis.cutAt("WAIT", () -> {
        });
        assertFails("The connection to Redis was lost during the write of [cosid:{shop.order}.adder]", this::seal);
        assertEquals("WAIT without a write -> 1", redis.lastWait(), "the server did answer the replay");
        redis.replicate(true);
        // The failed run had sealed 1000: the rerun finds 1000 + GAP and starts 5.0 above that.
        assertEquals(1000 + GAP + GAP, seal());
    }

    // The new primary has no replica yet, which looks like a node that needs no WAIT.
    @Test
    void aSealFollowedByAFailoverFails() {
        redis.replicate(false);
        redis.cutAt("INFO", redis::failOver);
        assertFails("The connection to Redis was lost during the write of [cosid:{shop.order}.adder]", this::seal);
        assertEquals(1000 + GAP, seal(), "the failover lost the seal: the rerun makes it");
    }

    // Redis 7.2 and later: a rerun that finds the value raised has to write, or WAIT covers nothing.
    @Test
    void aRaiseWhoseWaitIsReplayedFailsUntilAReplicaHasIt() {
        redis.replicate(false);
        redis.cutAt("WAIT", () -> {
        });
        assertFails("The connection to Redis was lost during the write of [cosid:{shop/order}]", this::raise);
        assertFails("The write of [cosid:{shop/order}] reached no replica", this::raise);
        redis.replicate(true);
        assertEquals(new RangeState("shop/order", 1001, false), raise());
        assertEquals("WAIT after a write -> 1", redis.lastWait());
    }

    @Test
    void aPrepareWhoseWaitIsReplayedFailsUntilAReplicaHasIt() {
        redis.replicate(false);
        redis.cutAt("WAIT", () -> {
        });
        assertFails("The connection to Redis was lost during the write of [cosid:{shop}:meta]", this::prepare);
        assertFails("The write of [cosid:{shop}:meta] reached no replica", this::prepare);
    }

    /**
     * A primary (RESP2) with one replica, holding a 4.x counter and what the target scripts write. As in Redis 7.2 and
     * later, {@code WAIT} counts the replicas that have the last write of its own connection: a connection that wrote
     * nothing is answered at once. A replica that is behind is not waited for: the answer is the one of a {@code WAIT}
     * that timed out.
     */
    private static final class FakePrimary implements AutoCloseable {
        private final ServerSocket server;
        private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
        private long segment = 1000;
        private long replicaSegment = segment;
        private Long raised;
        private boolean prepared;
        private int replicas = 1;
        private boolean replicating = true;
        private long offset;
        private long replicaOffset;
        private String cutAt;
        private Runnable atCut;
        private String lastWait;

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

        /** Whether the replica follows from now on; when it does, it has every write so far. */
        synchronized void replicate(boolean follow) {
            replicating = follow;
            wrote(0);
        }

        /** Runs {@code then} at the next such command, which is not answered: the connections are cut instead. */
        synchronized void cutAt(String command, Runnable then) {
            cutAt = command;
            atCut = then;
        }

        /** The replica is the primary now, with the writes it has, and has no replica itself yet. */
        synchronized void failOver() {
            segment = replicaSegment;
            offset = replicaOffset;
            replicas = 0;
        }

        synchronized String lastWait() {
            return lastWait;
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
            long[] lastWrite = new long[1];
            try (client) {
                DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream()));
                OutputStream out = client.getOutputStream();
                while (true) {
                    String[] command = new String[number(in)];
                    for (int i = 0; i < command.length; i++) {
                        command[i] = new String(in.readNBytes(number(in)), StandardCharsets.UTF_8);
                        in.skipNBytes(2);
                    }
                    String reply = reply(command, lastWrite);
                    if (reply == null) {
                        cut();
                        return;
                    }
                    out.write(reply.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            } catch (IOException gone) {
                // the client left, or was cut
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
        private synchronized String reply(String[] command, long[] lastWrite) {
            String name = command[0].toUpperCase(Locale.ROOT);
            if (name.equals(cutAt)) {
                cutAt = null;
                atCut.run();
                return null;
            }
            return switch (name) {
                // Lettuce goes on in RESP2.
                case "HELLO" -> "-ERR unknown command 'HELLO'\r\n";
                case "PING" -> "+PONG\r\n";
                case "INFO" -> bulk("# Replication\r\nrole:master\r\nconnected_slaves:" + replicas + "\r\n");
                case "GET" -> bulk(Long.toString(segment));
                case "INCRBY" -> {
                    segment += Long.parseLong(command[2]);
                    lastWrite[0] = wrote(1);
                    yield ":" + segment + "\r\n";
                }
                case "EVAL" -> {
                    // raise and prepare write what is missing; both also write what is there again, or a rerun writes nothing.
                    boolean raise = "2".equals(command[2]);
                    boolean done = raise ? raised != null : prepared;
                    String again = raise ? "\nredis.call('SET', KEYS[1], current)" : "redis.call('HSET', KEYS[1], 'limit', meta[1])";
                    if (!done || command[1].contains(again)) {
                        lastWrite[0] = wrote(1);
                    }
                    if (raise) {
                        raised = Long.parseLong(command[5]);
                        yield "*2\r\n" + bulk(command[5]) + bulk("0");
                    }
                    prepared = true;
                    yield "*1\r\n" + bulk("ok");
                }
                case "WAIT" -> {
                    int acknowledged = replicaOffset >= lastWrite[0] ? replicas : 0;
                    lastWait = "WAIT " + (lastWrite[0] > 0 ? "after" : "without") + " a write -> " + acknowledged;
                    yield ":" + acknowledged + "\r\n";
                }
                default -> "+OK\r\n";
            };
        }

        private long wrote(int writes) {
            offset += writes;
            if (replicating) {
                replicaOffset = offset;
                replicaSegment = segment;
            }
            return offset;
        }

        private static String bulk(String value) {
            return "$" + value.getBytes(StandardCharsets.UTF_8).length + "\r\n" + value + "\r\n";
        }
    }
}
