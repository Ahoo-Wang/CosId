# 故障排查

使用本排查手册，将报错信息、异常或告警指标映射到被破坏的不变式，并执行确定性的恢复步骤。

## 启动失败

| 错误 / 消息 | 根因 | 确定性处置动作 |
|---|---|---|
| `Invalid cosid.* configuration:` / `Invalid RuntimeSpec of namespace ...:` | 启动时一次性校验全部 spec 并列出所有问题（未知存储、缺少 `strategy`、错误 `codec` 项、重复的 machine 命名空间等） | 逐条修复列表中的所有问题；不会启动半成品运行时 |
| `Unknown cosid.* keys [...]` | 存在未绑定到任何属性的键（拼写错误、废弃的 4.x 键，或未加方括号的含点号映射名） | 修正拼写或删除 4.x 键；YAML 中含点号的生成器/machine/存储名需写为 `"[orders.Order]"` |
| `time-based generators [...] need a machine slot` | 启用了 `snowflake` 或 `cosid80` 生成器，但未配置 `cosid.machine`（或其指定的 `cosid.machines.<name>`） | 声明 `cosid.machine.leased` 或 `cosid.machine.static`（或对应的命名 machine） |
| `the layout has N node bits, fewer than ...` | `slot-offset + 2^bits > 2^layout.nodeBits`：布局的节点位数不足以容纳所有可能分配到的槽位 | 调小 machine 的 `bits`（`JS_SAFE_*` 最多 3，`SNOWFLAKE_*` 最多 10）、调小 `slot-offset` 或加宽 `node-bits` |
| `store [...] timeout ... exceeds batch.reserveTimeout ...` | 调用方自行执行补充时受存储超时约束，因此存储超时不得大于 `reserve-timeout` | 保持 `cosid.stores.<name>.timeout` ≤ 各号段生成器的 `reserve-timeout`（默认分别为 `2s` 与 `3s`） |
| `the epoch ... is in the future` | 布局的 `epoch` 晚于主机当前时钟，发号器会把所有调用都视为时钟回拨 | 修正布局的 `epoch` 或校准主机系统时钟 |
| `NamespaceMismatchException` | 存储中该命名空间已用不同的 `{limit, tolerance, slotOffset}` 初始化 | 统一共享该命名空间的所有实例的 `bits`、`tolerance` 与 `slot-offset`，或改用新的命名空间 |
| `No slot acquired in namespace [...] within ...` | 在整个 `acquire-timeout`（默认等于 `ttl`，`30s`）期间，`2^bits` 个槽位全部被占用或存储调用失败 | 检查存储连通性；若槽位耗尽，等待已崩溃实例的租约过期（`ttl`）、清理陈旧 pod，或在新的命名空间增大 `bits`；确保 Kubernetes `startupProbe` 长于 `acquire-timeout` |
| `a cosid80 id is only its text, but friendly text has no offset` | `friendly` 编解码器的时区（未设置时为系统时区）今后存在回拨时钟（夏令时），可能导致文本 ID 重复 | 所有实例一起切换为不落后于任何曾发号主机的固定偏移量（[如何选择偏移量](../../reference/config/generators.md#friendly-的时区)） |
| Bean 名冲突 | 生成器名与现有 Spring Bean 冲突 | 重命名生成器或冲突的 Bean |
| `cosid-server refuses to start without authentication` / token 错误 | 未开启 `allow-anonymous: true` 时未配置 token/client，或 token 少于 16 个字符、重复，或包含未解析的 `${...}` 占位符 | 通过 `cosid.server.auth.tokens` 或 `clients` 提供唯一的 ≥ 16 字符 token，或（仅限可信内网）设置 `allow-anonymous: true` |
| `cosid-server refuses management.server.port=...` | 将 Actuator 移至独立端口会绕过 `AuthFilter`，导致 `/actuator/cosid` 在未认证状态下暴露 | 移除 `management.server.port`，让 Actuator 保持在 `server.port`（健康检查仍通过 `public-paths` 公开） |

## 运行期间故障

| 现象 / 异常 | 可观测指标 / 健康状态 | 根因与确定性处置动作 |
|---|---|---|
| `SlotWindowExceededException` | `cosid.machine.window.exceeded`、`cosid.machine.window.remaining` ≤ 0、`cosid.machine.lease.renew.failures`、`cosid.machine.clock.skew` | 生成器在续约完成前触及窗口 ceiling（存储不可达/响应慢、进程长时间 GC 停顿，或主机时钟领先存储超过 `tolerance`）。恢复存储连通性并校准主机 NTP |
| `SlotLostException` | `cosid.machine.lease.lost`、健康检查 `cosid` = `DOWN` | 租约在长时间停顿或网络分区期间过期，或过期后被其他实例取得。`LeaseKeeper` 会自动重试重新获取；保持 readiness 探针包含 `cosid`，在重新取得槽位前摘除流量 |
| `ClockBackwardsException` | `cosid.clock.backwards{action="fail"}` | 主机时钟回拨超过 `regression.wait-up-to`（默认 `1s`）。排查 NTP 跳变或宿主机虚拟化时钟漂移；将 NTP 配置为平滑微调（slew）而非跳变（step） |
| `RangeUnavailableException` | `cosid.segment.refill.failures{name,error}`、`cosid.segment.held` = 0 | 手头号段耗尽且补充失败或超出 `reserve-timeout`。查看 `error` 标签与存储日志，检查存储可用性与 `lookahead` 余量 |
| `StoreTimeoutException` | `cosid.store.timeouts{store,operation}` | 存储调用超过 `cosid.stores.<name>.timeout`（`reserve`、`seal`、`acquire`、`renew`、`release`），或补充等待超过 `reserve-timeout`（`reserve-wait`）。排查存储延迟、锁竞争或网络卡顿 |
| `RangeSealedException` | `cosid.segment.refill.failures` | `periodic-segment` 请求了已超过 `seal-after` 并被封存的过去周期。校准落后的主机时钟（NTP） |
| `RangeExhaustedException` / `TimeOverflowException` | — | 号段计数器达到 `Long.MAX_VALUE`，或时间型布局耗尽 `time-bits` 时间范围。迁移到新的 key/命名空间或更宽的布局 |
| `GeneratorDisabledException` | `GET /actuator/cosid/{name}` 显示 `disabled: true` | 该生成器配置了 `disabled: true`（D24）。移除 `disabled: true` 或停止调用已禁用的生成器 |
| 启动后第一个 ID 阻塞等待 | 启动延迟 | 符合预期：新槽位持有者需等待自身时钟越过槽位的 `floor`（上一持有者的 `ceiling`，或 4.x 迁移刚完成时的 `W`，最多约 `source-skew` = 10s）。若等待过长，检查 NTP |
| 重复 owner key 告警 | `cosid.machine.owner.duplicates` > 0、`onDuplicateOwnerKey` | 两个存活进程推导出相同的 `owner-key`（如同一 `host:port` 上的两个运行时或复制的配置）。唯一性不受影响（各自获得独立槽位），但会破坏粘性/首选槽位复用；请设置不同的 `owner-key` |
| 号段 ID 出现间隙 | — | 符合设计预期（D19）：重启、超时与 `range-ttl` 会丢弃未用完的尾部区间，绝不会重复 |
| `cosid-server` 返回 `503` 或 `429` | `cosid.server.call.rejections{reason}` | `503`（`busy`，`Retry-After: 1`）：阻塞线程池已满——检查后端存储延迟并扩容副本或调整 `cosid.server.blocking`。`429`（`too_many_keys` / `too_many_namespaces`）：客户端触发 key 上限——排查动态拼接 key 的调用或调整 `cosid.server.limits` |

## Redis

- **带 `WAIT` 的写入抛出 `RedisStoreException`（确认副本数不足）**：在 `timeout` 内确认写入的副本数少于要求。写入结果未知，调用方会重试。持续失败意味着有副本宕机或复制严重滞后：请恢复副本，或在充分评估故障切换风险后显式调低 `options.wait`。
- **`RedisStoreException`（`The connection to Redis was lost before WAIT ...`）**：在 `WAIT` 完成前物理连接断开，并非副本数不足所致。请排查网络稳定性、空闲连接超时与主从切换，不要修改 `options.wait`。
- **单机 / Sentinel 的 `READONLY` 回复或连续超时**：通过 `RedisClient` 或 `options.uri` 管理的连接在收到 `READONLY` 回复、连续 3 次命令超时或连接失败时，CosId 会自动关闭并按需重建连接（对于存储自建的客户端，在 Lettuce 原生 `epoll`/`io_uring` 传输可用时还会配置 `TCP_USER_TIMEOUT`）。若反复重置，请排查 Redis 主从/Sentinel 故障切换状态。
- **有副本时传入共享的 `StatefulRedisConnection` 在打开时失败**：`WAIT` 按物理连接计数，不能安全地在共享连接上执行。请改传 `RedisClient`（或使用 `options.uri`），让存储独占连接。
- **Redis Cluster 中 `wait=auto` 在打开时因主节点配置不一致失败**：当集群中部分主节点有副本而另一部分没有时，`wait=auto` 会拒绝启动。请为每个主节点配置至少一个副本，或显式指定 `options.wait`。

## 获取更多诊断信息

- `GET /actuator/cosid` —— 查看每个生成器的布局、槽位、时间窗口、批量大小与手头持有的 ID。
- `GET /actuator/health/cosid` —— 查看每个 machine 的租约、`expiresInMillis`、`windowRemainingMillis`、`renewFailures` 与 `lastRenewError`。
- `GET /actuator/health/readiness`（在 `cosid-server` 上）—— 检查 `cosidServerStore` 后端存储连通性。
- 将日志器 `me.ahoo.cosid` 设为 `DEBUG`，获取详细的租约、号段补充与存储调用追踪日志。
