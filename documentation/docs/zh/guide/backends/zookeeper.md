# ZooKeeper

`cosid-store-zookeeper`：基于 Curator 5.9（`curator-framework` 5.9.0，并直接声明已修复安全问题的 `zookeeper` 3.10.0 与
`guava` 33.7.2-jre）的 `RangeStore` 与 `SlotLeaseStore`。**要求 ZooKeeper 3.8 或更高版本**（D27），主要目标为 3.9；
CI 在两者上都运行 TCK。3.7.2 与 3.6.4 通过过一次 TCK，但不承诺支持
（[全部结果](index.md#supported-versions-and-measured-compatibility)）。3.5 及更早版本预计会失败，因为 acquire
用只读 `multi`（3.6+）读取槽位。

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

**不含 Netty。** 该模块排除了 `org.apache.zookeeper:zookeeper` 传递引入的所有 `io.netty` 依赖：ZooKeeper 客户端默认使用
`ClientCnxnSocketNIO`，而 ZooKeeper 带来的 Netty 4.1 会与 Lettuce 7（需要 Netty 4.2）在 Linux 上共用 classpath 时冲突。
除非自行引入匹配的 Netty，否则不要把 `zookeeper.clientCnxnSocket` 设为 `ClientCnxnSocketNetty`。

## 配置

```yaml
cosid:
  stores:
    zk:
      type: zookeeper
      timeout: 3s                    # 每个存储操作的整体超时，包括重试
      options:
        connectString: zk-1:2181,zk-2:2181,zk-3:2181
```

客户端要么是 Spring 的（或你自己的）已启动的 `CuratorFramework`，由调用方关闭；要么由存储根据选项创建并负责关闭：

| 选项 | 默认值 | 含义 |
|---|---|---|
| `connectString` | `localhost:2181` | ZooKeeper 集群地址 |
| `sessionTimeout` | `60s` | 会话超时（必须为正） |
| `connectionTimeout` | `15s` | 连接超时（必须为正） |
| `blockUntilConnectedWait` | `10s` | `open` 等待首次连接的时长（必须为正） |
| `retry.baseSleepTime` / `retry.maxRetries` / `retry.maxSleep` | `100ms` / `5` / `500ms` | Curator 指数退避重试参数（非负） |

时长支持 `Duration`、毫秒数、ISO-8601（`PT5S`）或 `ms` / `s` / `m` / `h`。`StoreConfig.timeout`（必须为正）
约束每个存储操作的整体耗时——包括比较并交换与 `SessionExpiredException` 重试——超时时抛出
`StoreTimeoutException`（含 ZooKeeper 的 `OPERATIONTIMEOUT`）。代码中：
`new ZookeeperStore(curatorFramework, timeout)`。

## 节点

| 节点 | 数据 |
|---|---|
| `/cosid/range/{key}` | 下一个值的十进制文本，封存后追加 `:sealed`；永不删除，且**在任何 store 使用该 key 期间不得删除**（迁移工具的 `purge` 只能在所有实例停止后运行）：store 会在自己上次写入的版本上直接 CAS（遇竞争后接下来的 8 次预留改为先读后写），节点被重建到同一版本时会通过 `czxid` 发现并拒绝，但这次写入本身无法撤回 |
| `/cosid/slot/{ns}` | 以 `name=value` 行表示的命名空间元数据：`limit`、`tolerance` 与 `slotOffset`（5.0.0-alpha.1 写入的无 `slotOffset` 节点按 `0` 读取） |
| `/cosid/slot/{ns}/{slot}` | 以 `name=value` 行表示的槽位：`owner`、`incarnation`、`lastOwner`、**`fence`**、`ttl`、`tolerance`、`floor`、`expiresMin`、`ceilingMin`、`nextFloor`；首次 acquire 时创建，永不删除 |
| `/cosid/slot/{ns}/.clock` | 每次 acquire 都会写入；其 `mtime` 是过期判断所用的 `now` |
| `/cosid/owner/{ns}/{ownerKey}` | 该 key 上次持有的槽位（如 `3,7`），与每次 acquire 在同一个 `multi` 中写入；经 URL 编码并同时转义 `.` 与 `*` |

- **fence 存放在数据中**，而不是 `Stat.version`；version 只用于实现比较并交换。因此重建的节点无法让 fence 回退，
  运行时代码也绝不删除槽位节点。
- 租约时间取自产生它们的那次写入的 `mtime`：`expiresAt = max(expiresMin, mtime + ttl)`，
  `ceiling = max(ceilingMin, expiresAt + tolerance)`。下限来自被替换的那次写入，因此两者在一个任期内都不会回退。
- 一次 acquire 读取 `.clock` 与 owner 索引，然后只读取索引列出的槽位和 preferred 槽位。最小的空闲槽位按递增批次查找
  （32、64、…，每个只读 `multi` 最多 256 个槽位）。只有命名空间耗尽时才读取全部槽位。release 只写槽位节点；
  唯一性不依赖索引。
- 命名空间不能包含 `/`；区间 key 必须是合法的 ZooKeeper 路径。

## 运维前提：重建槽位节点 {#rebuild}

::: warning 人工重建槽位节点
如果槽位节点曾被恢复或人工重建（从备份恢复、迁移 ensemble），**请在时钟不落后于原节点 `mtime` 的服务器上写入它们**。
租约时间由 `mtime` 推导，因此在落后的时钟下恢复，可能发出与上一个持有者重叠的窗口。如果无法确保这一点，
**请在恢复后等待一个 ttl（加上 tolerance）再启动任何客户端**。
:::
