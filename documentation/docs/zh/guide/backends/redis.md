# Redis

`cosid-store-redis`：以 Lua 脚本实现的 `RangeStore` 与 `SlotLeaseStore`，由 Lettuce 通过最小的 `RedisScripts`
接口执行。它不依赖 Spring（D6）；Spring Data 适配器位于 `cosid-spring-boot-autoconfigure` 中。
**要求 Redis 7.0 或更高版本**（D27）。6.2.24 通过过一次 TCK，但不承诺支持。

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

## 持久化前提 {#durability}

::: danger 唯一性依赖于“已确认的写入不会丢失”
以下**二选一**：

- 单节点，开启 AOF 且 `appendfsync always`；或
- 有副本时，`WAIT` 覆盖**每一个**副本（`options.wait` 设为副本数）。

在异步复制下，故障切换可能丢失区间与租约的写入，进而发出重复的 ID。存储只在写入被确认后才使用区间或 ceiling，
但它无法让 Redis 保住这些写入。出于同样的原因，key 绝不能被淘汰：保持 `maxmemory-policy noeviction`（默认值）。
**若对唯一性要求严格，优先选择 [JDBC](jdbc.md) 或 [ZooKeeper](zookeeper.md)。**
:::

## 驱动版本 {#driver}

`cosid-store-redis` 基于 **Lettuce 7.9.0**（`7.9.0.RELEASE`，带来 Netty 4.2.17）构建与测试；Spring Boot
**4.2.1** 管理 **Lettuce 7.8.0**（`7.8.0.RELEASE`）与 Netty 4.2.22。应用实际拿到哪个版本取决于构建方式：

| 构建 | Lettuce | 说明 |
|---|---|---|
| Maven，`spring-boot-starter-parent` 或导入 Boot BOM | 7.8.0 | BOM 的版本优先；Netty 为 BOM 的 4.2.22 |
| Gradle，`platform("org.springframework.boot:spring-boot-dependencies")` | 7.9.0 | 取较高的版本 |

两种情况下存储都能运行。Maven 应用要指定 Lettuce 7.9.0，请设置 `<lettuce.version>7.9.0.RELEASE</lettuce.version>`。

## 配置

```yaml
cosid:
  stores:
    redis:
      type: redis
      timeout: 1s           # 每条命令的超时，也是 WAIT 的超时（向上取整到整毫秒）
      options:
        uri: redis://redis:6379
        wait: auto
```

| 选项 | 默认值 | 含义 |
|---|---|---|
| `uri` | | 未提供客户端时使用的 Redis URI |
| `cluster` | `false` | `uri` 指向 Redis Cluster |
| `wait` | `auto` | `auto`：服务端有副本时每次写入后执行 `WAIT 1`（打开时通过 `INFO replication` 判断；在集群中，通过 `INFO replication` 与 `CLUSTER REPLICAS` 检查每个持有槽位的主节点，若部分主节点有副本而另一些没有则打开失败）；`off`；或副本数。打开时解析一次并记录 INFO 日志：**增减副本后须重启应用** |
| `sweepBatch` | 16 | 一次 acquire 最多把多少个过期租约移回空闲集合 |

存储如何处理传入的客户端（`StoreConfig.client`，或 Spring 中上下文里的 Bean）：

| 客户端 | 存储的行为 |
|---|---|
| `RedisScripts`（Spring Data 适配器，用于 `RedisConnectionFactory`） | 原样使用，包括 `WAIT` |
| `RedisClient` / `RedisClusterClient` | 自行打开一个连接，并且只关闭这个连接 |
| `StatefulRedisConnection` / `StatefulRedisClusterConnection` | 在其上执行且绝不关闭它；`wait` 必须解析为 0，因为 `WAIT` 不能阻塞共享连接 |
| 无 | 根据 `uri` 创建客户端（集群模式开启定期与全部自适应拓扑刷新；Linux 下可用 epoll 或 io_uring 时启用下限 1 秒的 `TCP_USER_TIMEOUT`）并负责关闭 |

`StoreConfig.timeout`（必须为正）约束每条命令，同时作为 `WAIT` 的超时并向上取整到整毫秒（小于 1 毫秒的正超时按
1 毫秒处理，避免 `WAIT n 0` 永久等待）。命令超时会抛出原因为 `StoreTimeoutException` 的 `RedisStoreException`。

## `WAIT` 安全与故障切换重连

- **`WAIT` 重放防护：** `WAIT` 只统计它自己那条物理连接上的写入，因此每个脚本与它的 `WAIT` 共用一条连接。
  若脚本应答之后、`WAIT` 得到应答之前连接断开，Lettuce 会重连并在新连接上重放 `WAIT`，但该应答无法证明写入已落盘
  （故障切换后它来自另一台服务器；同一主节点上从 Redis 7.2 起，`WAIT` 只看该连接的最后一次写入，新连接没有写入会立即误答）。
  存储会监听连接断开，并让这类调用以 `RedisStoreException` 失败（结果未知；acquire、renew 与 reserve 可以重试，
  幂等重试的 acquire 会重写槽位行，使其 `WAIT` 覆盖本次返回的租约）。自定义 `RedisScripts` 必须遵守同一规则。
- **拒绝的 `WAIT` 拓扑：** 当 `wait > 0` 时，直接传入的 Lettuce `StatefulRedisMasterReplicaConnection` 与
  `MultiDbClient` 连接会被拒绝，因为它们可能静默切换物理连接。在 Spring Boot 中，`LettuceConnectionFactory`
  会交出原生客户端，只有 `RedisStaticMasterReplicaConfiguration` 留在 `SpringDataRedisScripts` 适配器上且**支持并监听
  `WAIT`**；`SpringDataRedisScripts` 会拒绝在 Redis Cluster 连接工厂、非 `LettuceConnectionFactory`
  的主从连接或配置了 `ReadFrom` 的 Sentinel `LettuceConnectionFactory` 上执行 `WAIT`——请改为提供 Lettuce
  `RedisClient` / `RedisClusterClient`，或设置 `wait: off`。
- **单机与 Sentinel 自动重连：** 由存储管理的单机与 Sentinel Lettuce 连接（通过 `RedisClient` 或 `options.uri`
  打开）会在收到 `READONLY` 应答、发生连接故障（`RedisConnectionException` / `IOException`）或出现 **连续 3 次命令超时**
  （任意成功调用或非 `READONLY` 服务端应答即清零）时关闭并懒替换当前固定连接，让 Lettuce 重新解析端点或向 Sentinel
  查询新主节点。关闭被替换的连接会立即标记其已关闭并停用其看门狗，保留在途 `WAIT` 的断连检测语义。
- **Redis Cluster 重定向：** 当 `wait > 0` 时，每次调用在服务于 key 哈希槽的节点连接上执行，并跟随 `MOVED` 与 `ASK`
  重定向（每次调用最多 2 次）：`MOVED` 会刷新集群拓扑（`refreshPartitions`）并在目标节点上执行；`ASK` 会先发 `ASKING`
  再在目标节点上执行脚本，脚本与 `WAIT` 仍共用该节点连接。`READONLY` 应答与连接故障也会触发拓扑刷新。

## Key

每组 key 共用一个 hash tag，因此每个脚本都在同一个 Cluster 节点上执行。key 永不删除（D23）。

| Key | 类型 | 内容 |
|---|---|---|
| `cosid:{key}` | string | 区间 key 的下一个值，十进制（超过 2^53 仍然精确） |
| `cosid:{key}:sealed` | string | 封存标记 |
| `cosid:{ns}:meta` | hash | 命名空间的 `limit`、`tolerance`、`slotOffset`（5.0.0-alpha.1 写入的 meta 无 `slotOffset`，按 `0` 读取） |
| `cosid:{ns}:slot` | hash | 槽位 → `ownerKey\|incarnation\|lastOwnerKey\|fence\|expiresAt\|floor\|ceiling\|nextFloor`（owner key 转义：`\` 写作 `\\`，`\|` 写作 `\p`） |
| `cosid:{ns}:free` | sorted set | 按编号排列的空闲槽位，通过 `ZADD NX` 预填 `0..limit-1` |
| `cosid:{ns}:live` | sorted set | 按 `expiresAt` 排列的存活租约 |
| `cosid:{ns}:owner` | hash | owner key → 它上次获取的槽位（粘性选择；条目数不超过 `limit`） |
| `cosid:{ns}:held` | hash | owner key → 行中记录该 key 的逗号分隔槽位（用于幂等重试与重复 owner key 检测） |

槽位行按位置解码（仅读前 8 个字段）；后续版本只能在末尾追加即使被旧脚本丢弃也安全的字段。一次 acquire 最多把
`sweepBatch` 个过期租约清扫回 `free`，然后依次尝试已持有的、preferred、粘性的以及最小的空闲槽位：只是若干次 hash 与
sorted set 操作，O(log n)，绝不扫描（4.x 在 Lua 中扫描）。存储时钟是脚本内的 `TIME`；Redis 7 复制脚本的效果，因此这是安全的。
