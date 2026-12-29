# 生产检查清单

CosId 5 的唯一性建立在存储端的单调号段计数器与槽位时间窗口不变式之上，而不是主机时钟或进程内存状态。可用性则取决于存储可达性、槽位余量以及优雅的实例生命周期。

## 上线前检查清单

- [ ] **按所需的持久性保证选择存储。** 若唯一性必须经受任何故障切换，选择 JDBC 或 ZooKeeper。Redis 仅在满足[其持久化前提](../backends/redis.md#durability)时使用（单节点开启 AOF `appendonly yes` + `appendfsync always`，或有副本时将 `options.wait` 设为副本总数以覆盖**每一个**副本——注意默认的 `wait=auto` 仅执行 `WAIT 1`——并保持 `maxmemory-policy noeviction`）。MongoDB 必须运行在副本集上并保持 `writeConcern: majority`（默认值）。
- [ ] **满足存储的最低支持版本**（MySQL 8.4、MariaDB 10.11、PostgreSQL 15、SQL Server 2019、Redis 7.0、副本集上的 MongoDB 6.0、ZooKeeper 3.8）。更早的版本[仅为实测记录，不受支持](../backends/index.md#supported-versions-and-measured-compatibility)。
- [ ] **提前创建表结构**（`schema-<dialect>.sql`）。`initSchema: true` 仅用于开发环境。
- [ ] **每个应用分配一个命名空间**，且所有实例保持一致。共享同一命名空间的实例共享槽位与 range key，并且必须使用相同的 `bits`、`tolerance` 与 `slot-offset`（不一致会在启动时抛出 `NamespaceMismatchException`）。
- [ ] **按峰值并发规划机器号位数**：`2^bits` 必须覆盖最大副本数 + 滚动更新超额实例（surge）+ 最近 `ttl + tolerance`（默认 31s）内被强制杀死的实例。同时满足 `slot-offset + 2^bits ≤ 2^layout.nodeBits`（默认 `slot-offset: 0` 时：`SNOWFLAKE_*` 最多 10，`JS_SAFE_*` 最多 3，`COSID_80` 最多 20）。
- [ ] **加固静态槽位（`cosid.machine.static`）。** 部署方必须自行保证槽位互斥，且 `state-file` 必须挂载在持久卷上。没有 `state-file` 时，跨重启的时钟回拨会导致重号。
- [ ] **对齐超时参数**：保持 `cosid.stores.<name>.timeout` ≤ 所有使用该存储的号段生成器的 `reserve-timeout`（默认分别为 `2s` 与 `3s`；启动时会校验）。
- [ ] **在主机与存储节点上运行 NTP。** 时钟偏差绝不会破坏唯一性（D22），但主机时钟领先存储超过 `tolerance` 时会在接近时间窗口 ceiling 时暂停发号，落后于存储时则会在获取新槽位后等待更久才能越过 floor。
- [ ] **加固 `cosid-server`**：配置 Bearer Token（每个至少 16 个字符；默认开启认证）并按客户端划分 `namespaces` / `key-prefixes`，在前端终结 TLS，至少运行两个副本，并让 Actuator 与 `server.port` 共用端口（开启认证时，服务端拒绝独立的 `management.server.port`）。
- [ ] **接入指标、告警与健康探针。** 采集 `cosid.*` 指标（见[指标与健康检查](monitoring.md)），并向编排系统暴露 `/actuator/health`。将 `cosid` 加入业务应用的 readiness 探针组，切勿加入 liveness。
- [ ] **优雅停机（`SIGTERM`，而不是 `SIGKILL`）。** 正常执行 `CosIdRuntime.close()` 会以精确的最后发号时间戳释放每个租用槽位（下一个持有者紧接其后开始），并把精确时间戳 fsync 到静态槽位的 `state-file`。强制杀死会使槽位复用最多推迟 `ttl + tolerance`。
- [ ] **在 Kubernetes 上**：按 [Kubernetes](kubernetes.md) 核对探针、槽位容量、`NetworkPolicy` 与 `terminationGracePeriodSeconds`。

## 告警运维手册

| 信号 | 受影响的不变式 / 故障模式 | 确定性处置动作 |
|---|---|---|
| 健康检查 `cosid` 为 `DOWN` | 某个已启动 machine 丢失租约（`lost: true`）或槽位绑定失效；时间型生成器以 `SlotLostException` 快速失败 | 查看 `/actuator/health/cosid`（`lastRenewError`、`renewFailures`）及存储可达性；确认 readiness 探针已将该 pod 移出 Service，直至 keeper 重新取得槽位 |
| 健康检查 `cosidServerStore` 为 `DOWN`（`cosid-server`） | 后端存储未通过 `cosid-server/readiness` 预留探针（2s 超时） | 查看 `/actuator/health/readiness` 的 `error` 详情与后端存储状态；readiness 探针会自动停止向该副本路由请求 |
| `cosid.machine.lease.renew.failures` 上升 | 存储不可达、响应慢或拒绝写入；时间型 ID 仍可继续发号直至时间窗口 ceiling | 检查存储延迟、连接池以及 `cosid.store.timeouts{operation="renew"}`；在 `cosid.machine.window.remaining` 归零前恢复存储 |
| `cosid.machine.window.remaining` 接近 `0` | 续约持续失败；时间型生成器即将抛出 `SlotWindowExceededException` | 立即优先恢复存储；若同时伴随 `cosid.machine.clock.skew` 偏高，一并排查主机 NTP |
| `cosid.machine.clock.skew` 超过 `tolerance / 2` | 主机时钟与存储时钟偏差过大；接近窗口 ceiling 时有暂停风险，选槽后等待 floor 时间变长 | 修复对应主机或存储节点的 NTP 同步；在未重新评估停机/故障切换窗口前，不要随意调大 `tolerance` |
| `cosid.segment.refill.failures` 上升 | 号段预留失败；手头余量（`lookahead`）耗尽后调用方将收到 `RangeUnavailableException` | 查看 `error` 标签与存储日志；检查 `cosid.store.timeouts{operation="reserve"}` 与数据库/Redis 可用性 |
| `cosid.store.timeouts` 上升 | 存储调用超出 `cosid.stores.<name>.timeout`（`reserve`、`seal`、`acquire`、`renew`、`release`），或调用方等待补充超出 `reserve-timeout`（`reserve-wait`） | 排查存储 I/O 饱和、慢查询或 Redis `WAIT` 副本延迟；核对 `timeout ≤ reserve-timeout` |
| `cosid.machine.owner.duplicates` > `0` | 两个存活运行时使用了相同的 `owner-key`（会破坏粘性/首选槽位复用，不影响唯一性） | 为每个实例设置不同的 `cosid.machine.leased.owner-key`（例如 pod 名称或独立的 `host:port`） |
| `cosid.clock.backwards{action="fail"}` > `0` | 主机时钟回拨幅度超过 `regression.wait-up-to`（默认 `1s`）；调用方收到 `ClockBackwardsException` | 排查宿主机虚拟化时钟或 NTP 跳变；确认 NTP 采用平滑微调（slew）而非直接跳变（step） |
| `cosid.server.call.rejections` > `0` | `busy`：阻塞线程池满（HTTP `503`）；`too_many_keys` / `too_many_namespaces`：触发客户端 key 上限（HTTP `429`） | `busy` 时排查后端存储延迟并扩容 `cosid-server` 副本或调整 `cosid.server.blocking`；`429` 时排查动态拼接 key 的异常客户端或调整 `cosid.server.limits` |

## 升级与重启

除租约外，5.x 实例是无状态的：滚动重启无需协调。重启后的实例通常会拿回之前的槽位（粘性选择）。配置了 `preferred-slot`（例如 StatefulSet 序号）时，会优先尝试该槽位。滚动扩容（surge）期间，额外的实例会获取其他空闲槽位。

只有一项配置变更**必须**停机协调：修改 `friendly` 文本的 `zone`（适用于 `cosid80` 生成器，以及仅以文本形式保存 ID 的 `snowflake` 生成器）。必须先停止所有使用旧时区的实例，再启动第一个使用新固定偏移量的实例。否则，旧时区实例在之后启动，或在丢失租约后拿到已停止的新偏移量实例释放的槽位时，会重复最近一小时的 ID（若原主机分布在不同时区，可能重复更多小时），除非旧时区当时正好与新偏移量一致。因此切勿用新偏移量做金丝雀发布，回退时也必须保留该偏移量（[如何选择偏移量及原因](../../reference/config/generators.md#friendly-的时区)）。

从 4.x 升级绝不是滚动升级：4.x 与 5.0 绝不在同一命名空间共存。请参照 [4.x → 5.0 迁移指南](../migration/from-4x.md)。
