# MongoDB

`cosid-store-mongo`: `RangeStore` and `SlotLeaseStore` over `mongodb-driver-sync`. **MongoDB 6.0 or later** (D26),
on a **replica set**: every operation reads with `majority` concern on the primary (`ReadPreference.primary()`) and, by
default, writes with `majority` concern. CI runs the TCK on 6.0 and 8.0. 4.4 and 5.0 passed the TCK once, which is not
a support commitment ([all results](index.md#supported-versions-and-measured-compatibility)).

::: code-group

```kotlin [Gradle (Kotlin)]
dependencies {
    implementation(platform("me.ahoo.cosid:cosid-bom:__COSID_VERSION__"))
    implementation("me.ahoo.cosid:cosid-store-mongo")
}
```

```xml [Maven]
<dependency>
    <groupId>me.ahoo.cosid</groupId>
    <artifactId>cosid-store-mongo</artifactId>
    <version>__COSID_VERSION__</version>
</dependency>
```

:::

**Sharded clusters are not verified** (no test runs through `mongos`). If you use one, do not shard the three cosid
collections (they hold a few rows per key and slot): unsharded, they live on the primary shard and every operation is
routed there, as on a replica set, and the store clock is that shard's. A sharded `cosid_slot` is not supported: its
`findOneAndUpdate` filters do not carry the shard key, which MongoDB before 7.1 refuses.

## Driver version {#driver}

`cosid-store-mongo` is built and tested on **mongodb-driver-sync 5.13.0**, the version Spring Boot **4.2.1** manages:
an application on Boot 4.2.1 gets 5.13.0 with Maven and with Gradle alike.

## Configuration

```yaml
cosid:
  stores:
    mongo:
      type: mongo
      timeout: 2s            # the driver's timeoutMS, positive (sub-millisecond rounded up to 1ms)
      options:
        uri: mongodb://mongo-1,mongo-2,mongo-3/?replicaSet=rs0
        database: cosid_db
```

| Option | Default | Meaning |
|---|---|---|
| `uri` | | required unless a `MongoClient` is the client (Spring Boot's bean is used when there is one) |
| `database` | `cosid_db` | database name |
| `writeConcern` | `majority` | `majority`, `acknowledged`, `w1`, `w2`, `w3`, `journaled` (any case), or a member count `n ≥ 1`; `unacknowledged`, `0` and anything else fail the store at open. Reads stay `majority` on the primary |

`StoreConfig.timeout` (positive) becomes the driver's `timeoutMS`, with sub-millisecond timeouts rounded up to `1ms`
(the driver treats `0` as no timeout). An operation that runs out of it fails with `StoreTimeoutException`. An injected
`MongoClient` is never closed by the store; one created from `uri` is closed with it.

::: warning Keep `writeConcern: majority`
Uniqueness rests on "an acknowledged write is never lost". Only `majority` guarantees it across a failover: with a
weaker write concern, a failover can lose range and lease writes that fewer than a majority acknowledged, and then hand
out duplicate ids. The provider logs a start-up `WARN` for every store with a weaker setting. `acknowledged` and
`journaled` leave `w` to the server default, which is not guaranteed to be majority, so they warn too.
:::

## Collections

| Collection | Documents |
|---|---|
| `cosid_range` | `{_id: key, next, sealed}`; `findOneAndUpdate` with upsert and a pipeline `next = ifNull(next, initialOffset) + size`, filtered on `sealed != true` and remaining capacity; `E11000` (a concurrent upsert) is retried up to 3 attempts |
| `cosid_slot` | `{ns, slot, ownerKey, incarnation, lastOwnerKey, fence, expiresAt, floor, ceiling, nextFloor, writtenAt}` with a unique index on `(ns, slot)` (`ns_slot`) and an index on `(ns, lastOwnerKey)` (`ns_lastOwnerKey`), all slots created up front; each step of the slot choice is a `findOneAndUpdate` whose filter tests "free" with `$expr` and `$$NOW` and carries the fence, stamping `writtenAt = $$NOW` in the same pipeline write |
| `cosid_namespace` | `{_id: ns, limit, toleranceMs, slotOffset}` of each namespace (5.0.0-alpha.1 documents without `slotOffset` read as `0`); concurrent first-use `E11000` is retried up to 5 attempts |

The store clock is `$$NOW`, so `storeNow` and `expiresAt` come from the same write.

Stores of 5.0.0-alpha.1 also created the index `ns_ownerKey` on `cosid_slot`, which no query uses any more. It does
no harm; to drop it:

```js
db.cosid_slot.dropIndex("ns_ownerKey")
```
