# Redis

`cosid-store-redis`: `RangeStore` and `SlotLeaseStore` as Lua scripts, run through the minimal `RedisScripts`
interface by Lettuce. It has no Spring dependency (D6); the Spring Data adapter lives in `cosid-spring-boot-autoconfigure`.
**Redis 7.0 or later** (D27). 6.2.24 passed the TCK once, which is not a support commitment.

::: code-group

```kotlin [Gradle (Kotlin)]
dependencies {
    implementation(platform("me.ahoo.cosid:cosid-bom:__COSID_VERSION__"))
    implementation("me.ahoo.cosid:cosid-store-redis")
}
```

```xml [Maven]
<dependency>
    <groupId>me.ahoo.cosid</groupId>
    <artifactId>cosid-store-redis</artifactId>
    <version>__COSID_VERSION__</version>
</dependency>
```

:::

## Durability precondition {#durability}

::: danger Uniqueness rests on "an acknowledged write is never lost" (已确认的写入不会丢失)
Run **one** of:

- a single node with AOF and `appendfsync always`, or
- replicas with `WAIT` covering **every** replica (`options.wait` set to the replica count).

Under asynchronous replication a failover can lose range and lease writes, and then hand out duplicate ids. The store
uses a range or a ceiling only after its write is acknowledged, but it cannot make Redis keep it. For the same reason
the keys must never be evicted: keep `maxmemory-policy noeviction` (the default). **Where uniqueness is strict,
prefer [JDBC](jdbc.md) or [ZooKeeper](zookeeper.md).**
:::

## Driver version {#driver}

`cosid-store-redis` is built and tested on **Lettuce 7.9.0** (`7.9.0.RELEASE`, bringing Netty 4.2.17); Spring Boot
**4.2.1** manages **Lettuce 7.8.0** (`7.8.0.RELEASE`) and Netty 4.2.22. Which one an application gets depends on its
build:

| Build | Lettuce | Notes |
|---|---|---|
| Maven, `spring-boot-starter-parent` or the Boot BOM imported | 7.8.0 | the BOM's version wins; Netty is the BOM's 4.2.22 |
| Gradle, `platform("org.springframework.boot:spring-boot-dependencies")` | 7.9.0 | the higher version wins |

The store runs on both. To select Lettuce 7.9.0 with Maven, set `<lettuce.version>7.9.0.RELEASE</lettuce.version>`.

## Configuration

```yaml
cosid:
  stores:
    redis:
      type: redis
      timeout: 1s           # every command, and the WAIT timeout (rounded up to whole ms)
      options:
        uri: redis://redis:6379
        wait: auto
```

| Option | Default | Meaning |
|---|---|---|
| `uri` | | a Redis URI, when no client is given |
| `cluster` | `false` | `uri` names a Redis Cluster |
| `wait` | `auto` | `auto`: `WAIT 1` after every write when the server has replicas (`INFO replication` at open; in a cluster, each primary serving slots is checked via `INFO replication` and `CLUSTER REPLICAS`, and open fails if some primaries have replicas and others none); `off`; or the replica count. Resolved once at open and logged at INFO: **restart the application after adding or removing replicas** |
| `sweepBatch` | 16 | expired leases one acquire moves back to the free set, at most |

What the store does with the client it is given (`StoreConfig.client`, or the context's bean in Spring):

| Client | What the store does |
|---|---|
| `RedisScripts` (the Spring Data adapter, for a `RedisConnectionFactory`) | uses it as it is, `WAIT` included |
| `RedisClient` / `RedisClusterClient` | opens a connection of its own and closes only that one |
| `StatefulRedisConnection` / `StatefulRedisClusterConnection` | runs on it and never closes it; `wait` must resolve to 0, since `WAIT` must not block a shared connection |
| none | creates a client from `uri` (enabling periodic and adaptive topology refresh for Cluster, and Linux `TCP_USER_TIMEOUT` with a 1 s floor when epoll or io_uring is available) and closes it |

`StoreConfig.timeout` (positive) bounds every command and is the `WAIT` timeout, rounded up to whole milliseconds (a
positive timeout below 1 ms becomes 1 ms so `WAIT n 0` never waits forever). A command timeout fails with
`RedisStoreException` whose cause is a `StoreTimeoutException`.

## `WAIT` safety and failover reconnect

- **`WAIT` replay safety:** `WAIT` only counts writes made on its own physical connection, so each script and its
  `WAIT` run on one connection. When the connection drops after the script reply and before `WAIT` is answered, Lettuce
  reconnects and replays `WAIT` on the new connection, but that reply does not vouch for the write (after a failover it
  comes from another server; on the same primary from Redis 7.2 on, `WAIT` checks the connection's last write and
  answers at once because the new connection wrote nothing). The store watches the connection and fails such a call with
  `RedisStoreException` (outcome unknown; acquire, renew and reserve may be retried, and an idempotent retried acquire
  rewrites the slot row so its `WAIT` covers the lease it returns). A custom `RedisScripts` must keep the same rule.
- **Refused `WAIT` topologies:** when `wait > 0`, a direct Lettuce `StatefulRedisMasterReplicaConnection` or
  `MultiDbClient` connection is refused because it can switch physical connections silently. In Spring Boot,
  `LettuceConnectionFactory` hands off its native client except for `RedisStaticMasterReplicaConfiguration`, which uses
  `SpringDataRedisScripts` and **is watched and supported with `WAIT`**; `SpringDataRedisScripts` refuses `WAIT` on a
  Redis Cluster connection factory, on a master/replica connection of a factory other than `LettuceConnectionFactory`,
  or on a Sentinel `LettuceConnectionFactory` configured with `ReadFrom` — give the store a Lettuce `RedisClient` /
  `RedisClusterClient` or set `wait: off`.
- **Standalone and Sentinel reconnect:** store-managed standalone and Sentinel Lettuce connections (opened via
  `RedisClient` or `options.uri`) close and lazily replace the pinned connection on `READONLY` replies, connection
  failures (`RedisConnectionException` / `IOException`), and **3 consecutive command timeouts** (reset on any successful
  call or non-`READONLY` server reply), so Lettuce re-resolves the endpoint or queries Sentinel for the new primary.
  Closing a replaced connection immediately marks it closed and disables its watchdog, preserving `WAIT` disconnect
  detection for any in-flight call.
- **Redis Cluster redirects:** with `wait > 0`, each call runs on the node serving the keys' hash slot and follows
  `MOVED` and `ASK` redirects (up to 2 per call): `MOVED` refreshes the cluster topology (`refreshPartitions`) and runs
  on the target node; `ASK` sends `ASKING` followed by the script on the target node, with script and `WAIT` still
  sharing that node's connection. `READONLY` replies and connection failures also trigger a topology refresh.

## Keys

Each group of keys shares one hash tag, so every script runs on one Cluster node. Keys are never deleted (D23).

| Key | Type | Content |
|---|---|---|
| `cosid:{key}` | string | the next value of a range key, decimal (exact beyond 2^53) |
| `cosid:{key}:sealed` | string | the seal marker |
| `cosid:{ns}:meta` | hash | `limit`, `tolerance`, `slotOffset` of the namespace (5.0.0-alpha.1 meta without `slotOffset` reads as `0`) |
| `cosid:{ns}:slot` | hash | slot → `ownerKey\|incarnation\|lastOwnerKey\|fence\|expiresAt\|floor\|ceiling\|nextFloor` (owner keys escaped: `\` as `\\`, `\|` as `\p`) |
| `cosid:{ns}:free` | sorted set | free slots by number, prefilled `0..limit-1` by `ZADD NX` |
| `cosid:{ns}:live` | sorted set | live leases by `expiresAt` |
| `cosid:{ns}:owner` | hash | owner key → the slot it took last (sticky choice; at most `limit` entries) |
| `cosid:{ns}:held` | hash | owner key → comma-separated slots whose row names it (idempotent retries and duplicate owner keys) |

A slot row is decoded by position (first 8 fields only); future fields may only be appended if safe to lose when an
older script writes the row back. An acquire sweeps at most `sweepBatch` expired leases into `free`, then tries the
held, preferred, sticky and lowest free slot: a few hash and sorted-set operations, O(log n), never a scan (4.x scanned
in Lua). The store clock is `TIME` inside the script; Redis 7 replicates script effects, so that is safe.
