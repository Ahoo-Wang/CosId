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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * An in-process Redis (RESP2) that does on cue what a container cannot: cut a connection while its {@code WAIT} is
 * pending, fail over to a replica without the last writes, keep a client out. It is a primary with one replica, and
 * runs the reserve and the acquire script, told apart by their number of keys.
 *
 * <p>{@code WAIT} counts as Redis 7.2 and later do: a replica counts once it has the last write <em>of the asking connection</em>, so
 * a connection that wrote nothing gets its answer at once. A replica that is behind is not waited for: the answer is
 * the one of a {@code WAIT} that timed out.
 */
final class FakeRedis implements AutoCloseable {
    /** A {@code WAIT} the server answered: whether its connection had written before, and the replicas it counted. */
    record Wait(boolean wrote, int replicas) {
    }

    private final ServerSocket server;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final List<Wait> waits = new ArrayList<>();
    private final java.util.concurrent.atomic.AtomicInteger accepted = new java.util.concurrent.atomic.AtomicInteger();
    private Data primary = new Data();
    private Data replica = new Data();
    private boolean replicating = true;
    private boolean readOnly;
    private int hangScripts;
    /** What to run at the next command of a name, instead of answering it. */
    private final Map<String, Runnable> cuts = new HashMap<>();
    private String clusterNodes = "";
    private FakeRedis movedTo;
    private volatile CountDownLatch gate = new CountDownLatch(0);
    private volatile CountDownLatch knock = new CountDownLatch(0);
    private volatile CountDownLatch stalled = new CountDownLatch(0);

    FakeRedis() {
        try {
            server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Thread.ofVirtual().start(() -> {
            try {
                while (true) {
                    Socket client = server.accept();
                    accepted.incrementAndGet();
                    clients.add(client);
                    knock.countDown();
                    Thread.ofVirtual().start(() -> serve(client));
                }
            } catch (IOException closed) {
                // the server was closed
            }
        });
    }

    String uri() {
        return "redis://127.0.0.1:" + server.getLocalPort();
    }

    int port() {
        return server.getLocalPort();
    }

    int acceptedConnections() {
        return accepted.get();
    }

    int openConnections() {
        return clients.size();
    }

    /** When true, scripts fail with a {@code READONLY} reply without dropping the connection. */
    synchronized void readOnly(boolean value) {
        readOnly = value;
    }

    /** The next {@code count} script commands stall without answering until {@link #releaseStalled()} or disconnect. */
    synchronized void hangScripts(int count) {
        hangScripts = count;
        stalled = new CountDownLatch(1);
    }

    void releaseStalled() {
        stalled.countDown();
    }

    /** Whether the replica follows from now on; when it does, it has every write so far. */
    synchronized void replicate(boolean follow) {
        replicating = follow;
        if (follow) {
            replica = primary.copy();
        }
    }

    /** Runs {@code then} at the next {@code WAIT}, which is not answered: every connection is cut instead. */
    synchronized void cutAtWait(Runnable then) {
        cuts.put("WAIT", then);
    }

    /** Every connection is cut at the next script by digest, which does not run. */
    synchronized void cutAtScript() {
        cuts.put("EVALSHA", () -> {
        });
    }

    /** The replica is the primary now, with the writes it has; another replica follows it. */
    synchronized void failOver() {
        primary = replica;
        replicate(true);
    }

    /** Every key is on {@code target} now. */
    synchronized void moveTo(FakeRedis target) {
        movedTo = target;
    }

    /** One cluster of the servers, the first of them serving every slot. */
    static void cluster(FakeRedis... servers) {
        for (FakeRedis self : servers) {
            StringBuilder nodes = new StringBuilder();
            for (FakeRedis node : servers) {
                int port = node.server.getLocalPort();
                nodes.append("node-").append(port).append(" 127.0.0.1:").append(port).append("@1").append(port)
                    .append(node == self ? " myself,master" : " master").append(" - 0 0 1 connected")
                    .append(node == servers[0] ? " 0-16383" : "").append('\n');
            }
            synchronized (self) {
                self.clusterNodes = nodes.toString();
            }
        }
    }

    /** New connections get no answer until {@link #release()}: the client stays disconnected. */
    void hold() {
        knock = new CountDownLatch(1);
        gate = new CountDownLatch(1);
    }

    /** Waits for a client to connect since {@link #hold()}: after a {@link #cut()} it knows by then that it was cut. */
    void awaitClient() throws InterruptedException {
        if (!knock.await(10, TimeUnit.SECONDS)) {
            throw new AssertionError("no client connected");
        }
    }

    void release() {
        gate.countDown();
    }

    /** Drops every connection; clients may connect again. */
    void cut() {
        for (Socket client : List.copyOf(clients)) {
            close(client);
        }
    }

    /** The {@code WAIT}s answered so far. */
    synchronized List<Wait> waits() {
        return List.copyOf(waits);
    }

    @Override
    public void close() {
        try {
            server.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            release();
            releaseStalled();
            cut();
        }
    }

    private void close(Socket client) {
        clients.remove(client);
        try {
            client.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void serve(Socket client) {
        Connection connection = new Connection();
        try (client) {
            DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream()));
            OutputStream out = client.getOutputStream();
            CountDownLatch opened = gate;
            while (true) {
                String[] command = new String[number(in)];
                for (int i = 0; i < command.length; i++) {
                    command[i] = new String(in.readNBytes(number(in)), StandardCharsets.UTF_8);
                    in.skipNBytes(2);
                }
                opened.await();
                if (shouldHang(command)) {
                    stalled.await();
                }
                String reply = reply(connection, command);
                if (reply == null) {
                    cut();
                    return;
                }
                out.write(reply.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (IOException | InterruptedException gone) {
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
    private synchronized String reply(Connection connection, String[] command) {
        String name = command[0].toUpperCase(Locale.ROOT);
        Runnable cut = cuts.remove(name);
        if (cut != null) {
            cut.run();
            return null;
        }
        return switch (name) {
            // Lettuce goes on in RESP2.
            case "HELLO" -> "-ERR unknown command 'HELLO'\r\n";
            case "PING" -> "+PONG\r\n";
            case "INFO" -> bulk("# Replication\r\nrole:master\r\nconnected_slaves:1\r\n");
            case "CLUSTER" -> bulk(clusterNodes);
            case "EVALSHA" -> primary.scripts.contains(command[1]) ? script(connection, command) : "-NOSCRIPT No matching script. Please use EVAL.\r\n";
            case "EVAL" -> {
                primary.scripts.add(Script.sha1(command[1]));
                yield script(connection, command);
            }
            case "WAIT" -> {
                int acknowledged = replica.offset >= connection.lastWrite ? 1 : 0;
                waits.add(new Wait(connection.lastWrite > 0, acknowledged));
                yield ":" + acknowledged + "\r\n";
            }
            default -> "+OK\r\n";
        };
    }

    private synchronized boolean shouldHang(String[] command) {
        String name = command[0].toUpperCase(Locale.ROOT);
        if (hangScripts > 0 && ("EVALSHA".equals(name) || "EVAL".equals(name))) {
            hangScripts--;
            return true;
        }
        return false;
    }

    private String script(Connection connection, String[] command) {
        if (readOnly) {
            return "-READONLY You can't write against a read only replica.\r\n";
        }
        if (movedTo != null) {
            return "-MOVED 0 127.0.0.1:" + movedTo.server.getLocalPort() + "\r\n";
        }
        int keys = Integer.parseInt(command[2]);
        List<String> args = List.of(command).subList(3 + keys, command.length);
        String reply = switch (keys) {
            case 2 -> array("reserved", Long.toString(primary.counters.merge(command[3], Long.parseLong(args.get(0)), Long::sum)));
            case 6 -> primary.acquire(args.get(4), Long.parseLong(args.get(2)));
            default -> throw new IllegalArgumentException("unknown script of " + keys + " keys");
        };
        connection.lastWrite = ++primary.offset;
        if (replicating) {
            replica = primary.copy();
        }
        return reply;
    }

    private static String bulk(String value) {
        return "$" + value.getBytes(StandardCharsets.UTF_8).length + "\r\n" + value + "\r\n";
    }

    private static String array(String... values) {
        StringBuilder array = new StringBuilder("*" + values.length + "\r\n");
        for (String value : values) {
            array.append(bulk(value));
        }
        return array.toString();
    }

    private static final class Connection {
        /** The offset of the last write of this connection, 0 before the first. */
        private long lastWrite;
    }

    /** What a node holds: the range counters, one slot, the scripts it knows, and its replication offset. */
    private static final class Data {
        private final Map<String, Long> counters = new HashMap<>();
        private final Set<String> scripts = new HashSet<>();
        private String holder;
        private long expiresAt;
        private long offset;

        Data copy() {
            Data copy = new Data();
            copy.counters.putAll(counters);
            copy.scripts.addAll(scripts);
            copy.holder = holder;
            copy.expiresAt = expiresAt;
            copy.offset = offset;
            return copy;
        }

        /** Slot 0 for the first owner, and again for that owner: acquire.lua writes its row in both cases. */
        String acquire(String incarnation, long ttl) {
            long now = System.currentTimeMillis();
            boolean again = incarnation.equals(holder);
            if (!again) {
                holder = incarnation;
                expiresAt = now + ttl;
            }
            String expiry = Long.toString(expiresAt);
            return array("acquired", again ? "IDEMPOTENT" : "LOWEST", "0", "0", "1", expiry, "0", expiry, Long.toString(now));
        }
    }
}
