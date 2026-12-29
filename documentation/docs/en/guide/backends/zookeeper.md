# ZooKeeper

`cosid-store-zookeeper`: `RangeStore` and `SlotLeaseStore` on Curator 5.9 (`curator-framework` 5.9.0, with direct
patched `zookeeper` 3.10.0 and `guava` 33.7.2-jre). **ZooKeeper 3.8 or later** (D27), 3.9 the primary target; CI runs
the TCK on both. 3.7.2 and 3.6.4 passed the TCK once, which is not a support commitment
([all results](index.md#supported-versions-and-measured-compatibility)). 3.5 and older are expected to fail, because
acquire reads slots with a read-only `multi` (3.6+).

::: code-group

```kotlin [Gradle (Kotlin)]
dependencies {
    implementation(platform("me.ahoo.cosid:cosid-bom:__COSID_VERSION__"))
    implementation("me.ahoo.cosid:cosid-store-zookeeper")
}
```

```xml [Maven]
<dependency>
    <groupId>me.ahoo.cosid</groupId>
    <artifactId>cosid-store-zookeeper</artifactId>
    <version>__COSID_VERSION__</version>
</dependency>
```

:::

**No Netty.** The module excludes every `io.netty` artifact that `org.apache.zookeeper:zookeeper` brings: the ZooKeeper
client uses `ClientCnxnSocketNIO` by default, and ZooKeeper's Netty 4.1 artifacts conflicted with Lettuce 7 (Netty 4.2)
when `cosid-store-redis` and `cosid-store-zookeeper` share a classpath on Linux. Do not set
`zookeeper.clientCnxnSocket` to `ClientCnxnSocketNetty` unless you add a matching Netty yourself.

## Configuration

```yaml
cosid:
  stores:
    zk:
      type: zookeeper
      timeout: 3s                    # each store operation as a whole, retries included
      options:
        connectString: zk-1:2181,zk-2:2181,zk-3:2181
```

Either Spring's (or your) started `CuratorFramework` is the client, and the caller closes it; or the store builds one
from the options and closes it:

| Option | Default | Meaning |
|---|---|---|
| `connectString` | `localhost:2181` | the ZooKeeper ensemble |
| `sessionTimeout` | `60s` | the session timeout (positive) |
| `connectionTimeout` | `15s` | the connection timeout (positive) |
| `blockUntilConnectedWait` | `10s` | how long `open` waits for the first connection (positive) |
| `retry.baseSleepTime` / `retry.maxRetries` / `retry.maxSleep` | `100ms` / `5` / `500ms` | Curator's exponential backoff retry settings (non-negative) |

Durations accept a `Duration`, milliseconds, ISO-8601 (`PT5S`), or `ms` / `s` / `m` / `h`. `StoreConfig.timeout`
(positive) bounds every store operation as a whole — compare-and-set and `SessionExpiredException` retries included —
and fails with `StoreTimeoutException` when exceeded (including ZooKeeper `OPERATIONTIMEOUT`). In code:
`new ZookeeperStore(curatorFramework, timeout)`.

## Nodes

| Node | Data |
|---|---|
| `/cosid/range/{key}` | the next value as decimal text, `:sealed` appended once sealed; never deleted, and it **must not be deleted while any store uses the key** (`purge` of the migration tool runs only with every instance stopped): a store compare-and-sets on the version it last wrote (falling back to read-then-write for 8 reserves on contention), and a node recreated to that version is detected by its `czxid` and refused, but the write itself cannot be taken back |
| `/cosid/slot/{ns}` | the namespace metadata as `name=value` lines: `limit`, `tolerance` and `slotOffset` (a 5.0.0-alpha.1 node without `slotOffset` reads as `0`) |
| `/cosid/slot/{ns}/{slot}` | the slot as `name=value` lines: `owner`, `incarnation`, `lastOwner`, **`fence`**, `ttl`, `tolerance`, `floor`, `expiresMin`, `ceilingMin`, `nextFloor`; created on first acquire, never deleted |
| `/cosid/slot/{ns}/.clock` | written by each acquire; its `mtime` is the `now` of the expiry check |
| `/cosid/owner/{ns}/{ownerKey}` | the slots last owned by the key (e.g. `3,7`), written in the same `multi` as each acquire; URL-encoded with `.` and `*` escaped |

- **The fence is in the data**, not `Stat.version`; the version only implements the compare-and-set. So a recreated node
  cannot move the fence back, and run-time code never deletes a slot node.
- Lease times come from the `mtime` of the write that produced them: `expiresAt = max(expiresMin, mtime + ttl)` and
  `ceiling = max(ceilingMin, expiresAt + tolerance)`. The lower bounds come from the replaced write, so neither goes
  back within a term.
- An acquire reads `.clock` and the owner index, then only the slots the index lists and the preferred one. The lowest
  free slot is searched in growing batches (32, 64, … up to 256 slots per read-only `multi`). Only an exhausted
  namespace reads every slot. A release writes the slot node alone; uniqueness does not depend on the index.
- Namespaces cannot contain `/`; a range key must be a valid ZooKeeper path.

## Operational precondition: rebuilding slot nodes {#rebuild}

::: warning Manual rebuild of slot nodes (人工重建槽位节点)
If slot nodes are ever restored or rebuilt by hand (a backup restore, a moved ensemble), **write them on a server whose
clock is not behind the original nodes' `mtime`**. Lease times derive from `mtime`, so a restore under a clock that
lags could hand a window that overlaps the previous holder's. If you cannot ensure that, **wait one ttl (plus
tolerance) after the restore before starting any client**.
:::
