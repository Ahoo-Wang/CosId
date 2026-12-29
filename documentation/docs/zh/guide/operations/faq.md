# 常见问题

**5.0 与 4.x 兼容吗？**
不兼容（D1）：Java API、`cosid.*` 配置与存储格式均不兼容。离线[迁移工具](../migration/from-4x.md)负责一次性迁移数据与配置；4.x 与 5.0 绝不在同一命名空间中同时运行。

**迁移之后 ID 是连续的，还是会跳变？**
会在 4.x 之后单调延续。5.0 沿用 4.x 的默认布局与 epoch（D16），号段从 4.x 最大值之后继续（`lastMaxId + 1 + gap`），时间型 ID 从迁移下界 `W` 之后继续。

**各主机时钟必须同步吗？**
对唯一性而言不需要：唯一性完全建立在存储端的单调时间窗口不变式之上（D22）。时钟偏差影响的是可用性：领先存储超过 `tolerance` 的主机在接近窗口 ceiling 时会暂停发号，落后于存储的主机则在获取新槽位后要等更久才能越过 floor。尽管如此，仍应在所有主机与存储节点上运行 NTP。

**如果进程冻结了一分钟会怎样？**
恢复时，它的时间戳已超过时间窗口 ceiling：时间型生成器会拒绝发号（抛出 `SlotWindowExceededException` 或 `SlotLostException`），直到完成续约或取得新槽位。在此期间，其他实例可以安全接管该过期槽位，其时间窗口严格从被冻结实例的 ceiling 之后开始。

**存储宕机时还能继续发号吗？**
号段：直到手头 ID 与预取区间耗尽为止，大约相当于 `lookahead`（默认 `1s`）的流量；调大 `lookahead` 可获得更长的缓冲时间。时间型生成器（`snowflake`、`cosid80`）：直到时间窗口 ceiling，即最近一次成功续约后约 `ttl − ttl/3 + tolerance`（默认 `30s` TTL 与 `1s` tolerance 下约 `21s`）。不提供在租约丢失后继续发号的选项（P1）。

**为什么号段 ID 有间隙？**
允许间隙，绝不允许重复（D19）。重启、等待超时以及 `range-ttl` 过期都会丢弃未用完的尾部区间。

**一个命名空间可以容纳多少个实例？**
使用租约槽位的时间型生成器最多容纳 `2^bits` 个并发实例（默认 `bits: 10`，即 `1024` 个），需计入滚动更新 surge 与近期被强制杀死的实例。号段生成器不消耗槽位。

**可以在运行时删除生成器吗？**
不可以（D17）：生成器集合在启动时固定。可将其标记为 `disabled: true`（D24），或在运行时启动前通过 `RuntimeSpecCustomizer` 修改 spec。

**如何清理旧的周期号段 key？**
仅支持离线清理（D23）：先停止该命名空间下的所有 5.0 实例，用 `cosid-migration purge --to … --namespace … --before 20250101 --dry-run` 预览，再改为 `--confirm-stopped` 执行删除。运行时代码只封存旧周期，绝不删除 key。

**应该选择哪种存储？**
已有关系型数据库就选 JDBC（支持事务、无额外组件）。已在运行 ZooKeeper 就选 ZooKeeper。追求最低延迟且满足[持久化前提](../backends/redis.md#durability)时选 Redis。MongoDB 需部署在副本集上并保持 `writeConcern: majority`。不希望业务服务直接持有存储凭据，或有非 JVM 客户端需要调用 `/ids` 时，选 `cosid-server`（`remote` 存储）。
