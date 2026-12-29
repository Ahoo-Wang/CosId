# 为什么选择 CosId

CosId 是面向 JVM 的分布式 ID 生成器：它发出的 ID 在服务的所有实例之间唯一（共用命名空间时也可以[跨服务唯一](concepts/slot-lease.md#跨服务全局唯一)），生成速度快到 ID 生成永远不会出现在性能剖析中，
并且形态符合应用的需要（`long`、短的 base-62 字符串、可读的时间型文本、按天编号的单据号，或按时间有序的 UUIDv7）。

本站描述的是 **CosId 5**。5.0 是一次不保留向后兼容的全新重写；离线[迁移工具](migration/from-4x.md)负责把 4.x 部署迁移过来。

| 版本线 | 分支 | Java / Spring Boot | 文档 |
|---|---|---|---|
| 5.x | `main`（默认分支） | 21+ / 4.2.1+（5.0.0–5.1.1 为 4.1.2+） | 本站 |
| 4.x | `4.x`（维护分支，只接受缺陷修复） | 17+ / 4.x | 由 4.x 发布 tag 构建的站点 |

## 第一性原理：三种唯一性来源

分布式 ID 生成器只有一个不可妥协的性质：**全局唯一**。有序性、吞吐、尾延迟、可用性与可读性都是可以有意识权衡的次要性质。任何分布式 ID 的唯一性都来自以下三种机制之一，CosId 三者全部提供：

| 来源 | 机制 | 安全不变式 / 协调 | CosId 策略 |
|---|---|---|---|
| **空间划分** | 将 `(time, slot, sequence)` 打包到互不相交的位段 | 对一个槽位上**时间窗口** `(floor, ceiling]` 的独占租约，由存储原子维护 `next floor >= previous ceiling`（窗口不变式 W） | `snowflake`、`cosid80` |
| **区间预留** | 从计数器原子地预留 `[start, end)`，本地通过无锁原子自增发放 | 每个区间一次原子自增；同一 key 返回的区间两两不相交且严格递增（S1–S6） | `segment`、`periodic-segment` |
| **随机性** | 48 位 Unix 毫秒时间戳、版本 7、16 位单调计数器（随机起点 `< 2^15`）、variant `0b10` 与 58 位随机数（RFC 9562） | 无需协调：跨实例以极高概率唯一，单实例内严格递增 | `uuidv7` |

## 三层架构

由于所有协调都可以归约到两个存储原语（`uuidv7` 甚至无需存储），CosId 5 将系统划分为清晰的三层：

```mermaid
flowchart TB
    A["装配层：Spring Boot / cosid-server / 纯 Java (RuntimeSpec -> CosIdRuntime)"]
    B["本地算法 (cosid-core)：Layout、TimeSequencer、Codecs、SegmentGenerator、LeaseKeeper、UuidV7Generator"]
    C1["RangeStore.reserve / seal"]
    C2["SlotLeaseStore.acquire / renew / release"]
    A --> B
    B --> C1
    B --> C2
```

- **装配层**：Spring Boot、`cosid-server`、`cosid-migration` 与纯 Java 都是构建在同一套 `RuntimeSpec` → `CosIdRuntime` 工厂之上的薄壳。
- **本地算法（`cosid-core`）**：位布局、序列器、编解码、自适应号段缓冲、周期切换与租约续约全部在纯 Java 中只实现一次，唯一运行时依赖是 `slf4j-api`。
- **协调原语**：每个后端（`jdbc`、`redis`、`mongo`、`zookeeper`、`remote`）只需实现 `RangeStore` 与 `SlotLeaseStore`，由同一套[存储 TCK](backends/test-suite.md) 验证。

## 如何选择策略

| 需求 | 使用 |
|---|---|
| 可排序的 63 位 ID，每个 ID 无需访问存储 | 基于租用（或静态）机器号槽位的 `snowflake` |
| JavaScript 客户端能以 `number` 精确持有的 ID | `snowflake` 加 `layout: JS_SAFE_MS`（53 位） |
| 每个 key 短而稠密、严格递增的 ID | `segment` |
| 每年、每月或每天重新开始的编号（`20261027-000042`） | `periodic-segment` |
| 超过 64 位，以文本形式 | `cosid80`（44 位毫秒、20 位节点、16 位序列） |
| 标准的 UUID，按时间有序，不需要 machine、存储与租约 | `uuidv7` |
| 由自己的生成器发号，与其他生成器一样被管理 | `custom` |
| 给不在 JVM 上或无法访问存储的客户端使用的 ID | [cosid-server](server.md) 的可选 `/ids` 端点 |

各自的配置见 [ID 配方](recipes.md)。

## CosId 5 的保证

- **唯一性不依赖任何时钟。** 机器号槽位以时间窗口 `(floor, ceiling]` 的形式租用；存储维护 `next floor >= previous ceiling`，生成器绝不发出窗口之外的时间戳。时钟只决定租约*何时*过期，这只影响可用性，绝不影响安全性。见[机器号槽位租约](concepts/slot-lease.md)。
- **允许间隙，绝不重复。** 所有失败路径（超时、崩溃、丢弃的区间）都只会丢失 ID。
- **没有全局状态。** 时间源、执行器、监听器与存储都通过注入提供；单个 JVM 可以运行多个相互独立的运行时，各自持有独立的 incarnation。
- **性能与特性均不低于 4.x**（D21）：每项 4.x 能力在 5.0 中都有对应，每个基准场景都以 4.1.1 为对比门槛（[基准测试](../reference/performance/benchmark.md)）。

## ID 方案的核心指标

- 业务 key 内的**唯一性**是唯一不能妥协的属性。
- **有序性**：ID 递增时 B+ 树索引的追加代价很低；纯随机 ID 会导致页分裂。Snowflake 与 UUIDv7 在跨实例上按时间趋势递增；号段在单个实例内严格递增。
- **吞吐与稳定性**：每次写入都要生成 ID，因此吞吐率和尾延迟（p99、p99.9）都很重要。CosId 让锁远离号段热路径，让所有等待远离 Snowflake 锁，并让 I/O 远离两者的热路径。
- **自治与可用性**：号段需要存储来补充（按时间预算预取可掩盖存储延迟），Snowflake 需要续约槽位租约（每 `ttl/3` 一次写入）以及正常时钟，而 UUIDv7 完全不需要存储。

<p align="center">
  <img src="/assets/design/monotonically-increasing.png" alt="单调递增"/>
</p>

<p align="center">
  <img src="/assets/design/trend-increasing.png" alt="趋势递增"/>
</p>

## 模块

| Artifact | 内容 |
|---|---|
| `cosid-core` | JPMS 模块 `me.ahoo.cosid.core`：生成器、编解码器、租约、`CosIdRuntime`、`@CosId` 字段填充；仅导出 9 个公开 API 包（`me.ahoo.cosid.internal` 保持封装）；只依赖 `slf4j-api` |
| `cosid-store-jdbc`、`-redis`、`-mongo`、`-zookeeper`、`-remote` | 实现 `RangeStore` 与 `SlotLeaseStore` 的五种存储后端 |
| `cosid-spring-boot-starter` | Spring Boot 集成（`cosid-core` + autoconfigure + `spring-boot-starter`）；自行添加所用的存储 artifact |
| `cosid-jackson`、`cosid-mybatis`、`cosid-spring-data-jdbc`、`cosid-activiti`、`cosid-flowable`、`cosid-axon` | 三方库集成，每个库一个 artifact（D29） |
| `cosid-sharding` | 仅依赖 `cosid-core` 的分片算法（`ModCycle`、`IntervalTimeline`、`CachedSharding`） |
| `cosid-store-tck` | 存储契约、`InMemoryStore`、`ManualClock` 与故障注入，用于测试 |
| `cosid-bom` | 以上所有已发布 artifact 的版本对齐 |
| cosid-server（Docker 镜像） | 远程存储与可选 `/ids` HTTP 服务；见 [cosid-server](server.md) |
| `cosid-migration.jar` | 离线 4.x → 5.0 迁移胖包 |
