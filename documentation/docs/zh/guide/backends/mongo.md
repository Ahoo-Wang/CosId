# MongoDB

`cosid-store-mongo`：基于 `mongodb-driver-sync` 的 `RangeStore` 与 `SlotLeaseStore`。**要求 MongoDB 6.0 或更高版本**（D26），
部署为**副本集**：每个操作都在主节点（`ReadPreference.primary()`）上以 `majority` concern 读取，默认也以
`majority` concern 写入。CI 在 6.0 与 8.0 上运行 TCK。4.4 与 5.0 通过过一次 TCK，但不承诺支持
（[全部结果](index.md#supported-versions-and-measured-compatibility)）。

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

**分片集群未经验证**（没有任何测试经过 `mongos`）。如果使用分片集群，不要对 cosid 的三个集合分片（每个 key、每个槽位只有几行）：
不分片时它们位于 primary shard 上，每个操作都路由到那里，与副本集相同，存储时钟取该 shard 的时钟。不支持对 `cosid_slot`
分片：它的 `findOneAndUpdate` 过滤条件不含分片键，MongoDB 7.1 之前会拒绝。

## 驱动版本 {#driver}

`cosid-store-mongo` 基于 **mongodb-driver-sync 5.13.0** 构建与测试，这正是 Spring Boot **4.2.1** 管理的版本：
Boot 4.2.1 上的应用无论用 Maven 还是 Gradle 都拿到 5.13.0。

## 配置

```yaml
cosid:
  stores:
    mongo:
      type: mongo
      timeout: 2s            # 驱动的 timeoutMS，必须为正（小于 1ms 向上取整为 1ms）
      options:
        uri: mongodb://mongo-1,mongo-2,mongo-3/?replicaSet=rs0
        database: cosid_db
```

| 选项 | 默认值 | 含义 |
|---|---|---|
| `uri` | | 必填，除非客户端是一个 `MongoClient`（存在 Spring Boot 的 Bean 时使用它） |
| `database` | `cosid_db` | 数据库名 |
| `writeConcern` | `majority` | `majority`、`acknowledged`、`w1`、`w2`、`w3`、`journaled`（不区分大小写），或成员数 `n ≥ 1`；`unacknowledged`、`0` 及其他值在打开存储时报错。读取始终在主节点上使用 `majority` |

`StoreConfig.timeout`（必须为正）作为驱动的 `timeoutMS`，小于 1 毫秒的正超时向上取整为 `1ms`
（驱动把 `0` 视作不设超时）。操作超时时抛出 `StoreTimeoutException`。存储绝不关闭注入的 `MongoClient`；
由 `uri` 自行创建的客户端会随存储一并关闭。

::: warning 保持 `writeConcern: majority`
唯一性以“已确认的写入不会丢失”为前提。只有 `majority` 能在故障切换后保证这一点：写关注更弱时，
故障切换可能丢失只被少数成员确认的区间与租约写入，进而发出重复 ID。对每个设置更弱的存储，provider 在启动时记录一条
`WARN`。`acknowledged` 与 `journaled` 把 `w` 交给服务端默认值，而它不保证是 majority，因此同样告警。
:::

## 集合

| 集合 | 文档 |
|---|---|
| `cosid_range` | `{_id: key, next, sealed}`；使用带 upsert 的 `findOneAndUpdate` 与 pipeline `next = ifNull(next, initialOffset) + size`，过滤条件为 `sealed != true` 与剩余容量充足；`E11000`（并发 upsert）最多重试 3 次 |
| `cosid_slot` | `{ns, slot, ownerKey, incarnation, lastOwnerKey, fence, expiresAt, floor, ceiling, nextFloor, writtenAt}`，在 `(ns, slot)` 上建唯一索引（`ns_slot`），在 `(ns, lastOwnerKey)` 上建索引（`ns_lastOwnerKey`），所有槽位预先创建；槽位选择的每一步是一次 `findOneAndUpdate`，其过滤条件用 `$expr` 与 `$$NOW` 判断“空闲”并带上 fence，在同一 pipeline 写入中打上 `writtenAt = $$NOW` |
| `cosid_namespace` | 每个命名空间的 `{_id: ns, limit, toleranceMs, slotOffset}`（5.0.0-alpha.1 写入的无 `slotOffset` 文档按 `0` 读取）；并发首次使用的 `E11000` 最多重试 5 次 |

存储时钟是 `$$NOW`，因此 `storeNow` 与 `expiresAt` 来自同一次写入。

5.0.0-alpha.1 的 store 还在 `cosid_slot` 上建了索引 `ns_ownerKey`，现在已没有查询用到它。保留它没有坏处；要删除时执行：

```js
db.cosid_slot.dropIndex("ns_ownerKey")
```
