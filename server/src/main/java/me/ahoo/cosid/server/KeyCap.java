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

package me.ahoo.cosid.server;

import me.ahoo.cosid.store.remote.RemoteApi;

import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * The cap on range keys (08-remote.md §2, 4.x {@code max-distributors}), per client, in memory, per server instance:
 * it bounds the keys one caller makes this instance pass on to the store.
 *
 * <ul>
 *     <li>A client may use at most {@code max-keys-per-namespace} keys in one namespace, and keys in at most
 *     {@code max-namespaces-per-client} namespaces (a key without {@code /} is a namespace of its own, so this bounds
 *     those too); a new key past either cap is a {@code 429}. Each client counts on its own: one cannot use up a shared
 *     namespace for the others.</li>
 *     <li>A key counts from its admission; when the reserve fails (store error, 503, ...) it is forgotten again unless
 *     another concurrent reserve confirmed or is still using the key, so only keys that the store reserved stay
 *     counted.</li>
 *     <li>A key unused for {@code key-idle-timeout} no longer counts (least recently used first).</li>
 * </ul>
 */
final class KeyCap {
    /**
     * An admitted reserve of one key: call {@link #confirm()} when the store reserved the key, or {@link #forget()}
     * when the reserve failed. Only the first outcome takes effect.
     */
    interface Admission {
        Admission NONE = new Admission() {
            @Override
            public void confirm() {
            }

            @Override
            public void forget() {
            }
        };

        void confirm();

        void forget();
    }

    private final int maxKeysPerNamespace;
    private final int maxNamespaces;
    private final long idleNanos;
    private final LongSupplier nanoTime;
    private final Rejections rejections;
    private final ConcurrentMap<Grant, Client> clients = new ConcurrentHashMap<>();

    KeyCap(ServerProperties.Limits limits, Rejections rejections) {
        this(limits.maxKeysPerNamespace(), limits.maxNamespacesPerClient(), limits.keyIdleTimeout(), System::nanoTime, rejections);
    }

    KeyCap(int maxKeysPerNamespace, int maxNamespaces, Duration idleTimeout, LongSupplier nanoTime, Rejections rejections) {
        this.maxKeysPerNamespace = maxKeysPerNamespace;
        this.maxNamespaces = maxNamespaces;
        this.idleNanos = idleTimeout.toNanos();
        this.nanoTime = nanoTime;
        this.rejections = rejections;
    }

    /**
     * Admits a key for a reserve of the client.
     *
     * @param grant the client
     * @param key   the range key
     * @return the admission to {@link Admission#confirm()} on success or {@link Admission#forget()} on failure
     * @throws ApiException {@code 429} when the key is new and past a cap
     */
    Admission admit(Grant grant, String key) {
        if (maxKeysPerNamespace == 0 && maxNamespaces == 0) {
            return Admission.NONE;
        }
        return clients.computeIfAbsent(grant, ignored -> new Client()).admit(key);
    }

    /** State of one key: last access time, whether any reserve succeeded, and how many unconfirmed reserves are in flight. */
    private static final class Entry {
        long lastUsed;
        boolean confirmed;
        int inFlight;

        Entry(long lastUsed) {
            this.lastUsed = lastUsed;
        }
    }

    /** The keys of one client: least recently used first, and their count per namespace. */
    private final class Client {
        private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
        private final Map<String, Integer> perNamespace = new HashMap<>();

        synchronized Admission admit(String key) {
            long now = nanoTime.getAsLong();
            evictIdle(now);
            Entry existing = entries.get(key);
            if (existing != null) {
                existing.lastUsed = now;
                if (existing.confirmed) {
                    return Admission.NONE;
                }
                existing.inFlight++;
                return admission(key, existing);
            }
            String namespace = Requests.namespaceOf(key);
            Integer count = perNamespace.get(namespace);
            if (count == null && maxNamespaces > 0 && perNamespace.size() >= maxNamespaces) {
                rejections.record(Rejections.TOO_MANY_NAMESPACES);
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, RemoteApi.TOO_MANY_NAMESPACES,
                    "This client already uses range keys in " + maxNamespaces + " namespaces (" + ServerProperties.PREFIX + ".limits.max-namespaces-per-client)");
            }
            if (count != null && maxKeysPerNamespace > 0 && count >= maxKeysPerNamespace) {
                rejections.record(Rejections.TOO_MANY_KEYS);
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, RemoteApi.TOO_MANY_KEYS,
                    "This client already uses " + maxKeysPerNamespace + " range keys in [" + namespace + "] (" + ServerProperties.PREFIX
                        + ".limits.max-keys-per-namespace)");
            }
            Entry entry = new Entry(now);
            entry.inFlight = 1;
            entries.put(key, entry);
            perNamespace.merge(namespace, 1, Integer::sum);
            return admission(key, entry);
        }

        private Admission admission(String key, Entry entry) {
            AtomicBoolean settled = new AtomicBoolean();
            return new Admission() {
                @Override
                public void confirm() {
                    if (settled.compareAndSet(false, true)) {
                        Client.this.confirm(entry);
                    }
                }

                @Override
                public void forget() {
                    if (settled.compareAndSet(false, true)) {
                        Client.this.forget(key, entry);
                    }
                }
            };
        }

        synchronized void confirm(Entry entry) {
            entry.confirmed = true;
            entry.inFlight--;
        }

        synchronized void forget(String key, Entry entry) {
            entry.inFlight--;
            if (!entry.confirmed && entry.inFlight == 0 && entries.get(key) == entry) {
                entries.remove(key);
                uncount(key);
            }
        }

        private void evictIdle(long now) {
            if (idleNanos == 0) {
                return;
            }
            Iterator<Map.Entry<String, Entry>> oldest = entries.entrySet().iterator();
            while (oldest.hasNext()) {
                Map.Entry<String, Entry> item = oldest.next();
                Entry entry = item.getValue();
                if (now - entry.lastUsed < idleNanos) {
                    return;
                }
                if (entry.inFlight == 0) {
                    oldest.remove();
                    uncount(item.getKey());
                }
            }
        }

        private void uncount(String key) {
            perNamespace.computeIfPresent(Requests.namespaceOf(key), (namespace, count) -> count == 1 ? null : count - 1);
        }
    }
}
