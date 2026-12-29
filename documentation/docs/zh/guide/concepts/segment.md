# 号段与周期号段

号段生成器通过**原子区间预留**保证唯一性：存储一步原子地分出互不相交的区间 `[start, end)`，生成器随后在本地用一次无锁 `AtomicLong` 自增发放其中的每个值。ID 在单个实例内稠密且严格递增，热路径无锁、无分配，每个区间只访问存储一次。

## 第一性原理：RangeStore 契约（S1–S6）

```java
public record Range(long start, long end) {}

public interface RangeStore extends AutoCloseable {
    /** Atomically reserves [start, start + size); a new key starts at initialOffset. */
    Range reserve(String key, long size, long initialOffset);
    /** Optional: seals the key; every later reserve fails while the value is kept. */
    default boolean seal(String key) { return false; }
}
```

每个存储后端都通过同一套 TCK 不变式验证：

| # | 不变式 |
|---|---|
| S1 | 同一 key 的区间两两不相交，并按完成顺序严格递增 |
| S2 | 新 key 的第一个区间从 `initialOffset` 开始；并发的首次预留中只有一个创建它 |
| S3 | 返回的 `Range` 就是权威事实：客户端从不推断边界（4.x 推断 `maxId - step`） |
| S4 | 允许间隙（超时、崩溃、丢弃的区间），绝不重复（D19） |
| S5 | 值位于 `[0, Long.MAX_VALUE)`：超出后抛出 `RangeExhaustedException`，绝不回绕 |
| S6 | 已封存的 key 绝不会被重建；运行时代码从不物理删除 key |

区间 key 为 `{namespace}/{generator}`，周期号段为 `{namespace}/{generator}/{period}`。

## 自适应缓冲与无锁热路径

```mermaid
flowchart LR
    C["调用方：generate()"] --> H["热路径：读 volatile current，AtomicLong 自增"]
    H -->|"value < end"| OK["返回 ID（无锁、无分配、无 I/O）"]
    H -->|"耗尽 / 过期"| S["慢路径：tryLock + 短暂自旋，switchLock"]
    S --> Q["从 ready 队列取区间并向 BatchSizer 记录消耗"]
    S -->|"readyValues < batch"| R["在虚拟线程执行器上锁外单飞调用 RangeStore.reserve"]
    R --> Q
```

```java
public final class BatchPolicy {                     // 通过 BatchPolicy.builder() 构造；BatchPolicy.DEFAULT 为全默认值
    public static final long DEFAULT_STEP = 100;
    public static final long DEFAULT_INITIAL_OFFSET = 1;
    public static final long DEFAULT_MAX_BATCH_VALUES = 1L << 20;  // 1,048,576
    public static final Duration MIN_RANGE_TTL = Duration.ofMillis(1);

    long step();                                     // 默认 100：最小预留规模
    long initialOffset();                            // 默认 1，与 4.x 一致（@CosId 中 0 表示未设置）
    Duration lookahead();                            // 默认 1s：手里余量的时间预算；ZERO 禁用预取
    long maxBatch();                                 // 默认 max(step * 1000, 2^20) 向上取整为 step 的倍数
    Duration reserveTimeout();                       // 默认 3s：调用方等待补充的上限
    Optional<Duration> rangeTtl();                   // 默认不设：超过该时长未用完的区间将被丢弃
    public static Builder builder();
    public static long defaultMaxBatch(long step);
    public BatchPolicy withStep(long step);
    public BatchPolicy withLookahead(Duration lookahead);
}
```

### 按时间预算自适应与短时突发保护

一次预留的规模为 `min(maxBatch, roundUpToStep(rate * lookahead))`，且不小于 `step`。繁忙的生成器取更大的区间，空闲的生成器保持小区间，因此重启绝不会浪费一大块号段。这一项 `lookahead` 时间预算取代了 4.x 的 `safeDistance`、`maxPrefetchDistance` 与预取周期。

为了防止**短时突发导致过度预留**，`BatchSizer` 按不少于 `lookahead` 的观察窗口度量消耗速率：

- **未满窗口（`elapsed < lookahead`）：** 已消耗的数量除以**完整的 `lookahead`**，而不是微小的亚毫秒突发耗时。1 毫秒内突发消耗 100 个 ID 只计作一个 `lookahead` 预算内的 100 个 ID，而不会被外推成每秒 100,000 个。
- **已满窗口（`elapsed >= lookahead`）：** 该窗口的速率按指数衰减（`decay = 0.5^(elapsed / lookahead)`）合入 `committedRate`，因此在空闲期间批量大小会自然回落至 `step`。

### 热路径、单飞补充与失败处理

- **无锁热路径：** `generate()` 只读取一次 `volatile RangeCursor` 并做一次原子自增。只有切换区间时才获取 `switchLock`（且先短暂自旋，因为切换只需微秒），`switchLock` **从不覆盖 I/O**。
- **单飞补充与调用方接手：** 任意时刻至多有一个 `RangeStore.reserve` 在 `refillExecutor`（默认虚拟线程）上执行。当 `ready` 为空且执行器尚未认领在途预留时，等待中的调用方会直接在锁外执行 `reserve` 并立即拿走 `range.start()`——关闭预取时无需线程切换开销（`lookahead: 0` 配合 `step: 1` 即与 4.x `DefaultSegmentId` 一致）。由于亲自执行 `reserve` 的调用方仅受存储超时约束，启动时会强制校验 `store.timeout <= reserveTimeout`。
- **超时不取消：** 等待超过 `reserveTimeout` 的调用方收到 `RangeUnavailableException`，但在途预留**不会**被取消，区间到达后照常入队（避免浪费号段，且每次补充只计一次 `reserve-wait` 存储超时事件）。
- **失败指数退避：** 补充失败后，没有可用值的调用方在重试时间之前快速抛出 `RangeUnavailableException`（`100ms` 起翻倍，上限 `5s`），避免重试风暴并触发 `onRefillFailed`。
- **客户端高水位防线：** `SegmentGenerator` 会把每个返回的区间与此前见过的最大值（`highWater`）比较，拒绝与历史重叠的区间并按补充失败处理，即使面对异常存储也能加固 S1。
- **用 `range-ttl` 保持跨实例趋势递增：** 设置后（最小 `1ms`），使用 `ExpiringRangeCursor` 丢弃持有超过 `range-ttl` 的区间，让多实例 ID 保持趋势递增。未设置时热路径完全不读取时钟。
- **可观测方法：** `SegmentGenerator` 暴露 `name()`、`key()`、`policy()`、`held()`（剩余可用值）与 `batch()`（下次预留大小），供 `CosIdRuntime.describe()` 与 Micrometer 指标使用。

## 周期号段

周期号段每年、每月或每天重新开始序列，适用于 `20261027-000042` 这类单据号（取代 4.x 的分组号段）：

```java
public final class PeriodicSegmentGenerator implements GroupedIdGenerator, AutoCloseable {
    public String name();
    public GroupedId generate();          // GroupedId(period, value)：("20261027", 42)
    public String currentPeriod();
    public long held();
    public long batch();
    public void close();
}

public final class PeriodicPolicy {       // 通过 PeriodicPolicy.builder() 构造；PeriodicPolicy.DEFAULT 为全默认值
    Duration prewarm();                   // 默认 1m：距当前周期结束该时长时创建并预热下一周期
    Optional<Duration> sealAfter();       // 默认不设：周期结束后经过该时长封存旧周期 key
    public static Builder builder();
}
```

- `Period.YEAR`、`YEAR_MONTH` 与 `YEAR_MONTH_DAY` 分别产生存储期号 `2026`、`202610` 与 `20261027`；**时区显式指定**（4.x 使用服务器默认时区）。
- 内部最多同时持有两个 `SegmentGenerator`：当前周期，以及从期末前 `prewarm` 开始预热的下一周期。因此跨越午夜时热路径无需同步访问存储，消除了 4.x 的跨期停顿。
- `seal-after` 在周期结束后经过指定时长时异步封存旧周期的存储 key（建议设为一天或更长）。时钟滞后、仍在请求旧周期的实例会收到 `RangeSealedException`：宁可失败也绝不冒重复风险（S6）。
- 运行时代码从不删除 key（D23）。旧周期通过 `cosid-migration purge --before <period>` 离线清理。
- 文本格式由编解码器列表配置：
  - 首项为 `date-prefix` 时将周期放在最前，后接值的编解码器。
  - 使用 `period` 项可将周期放在链路中的任意位置（例如业务前缀之后，对应 4.x 的 `before-prefix: true`），或关闭它（`enabled: false` 表示文本不含周期，此时不支持 `decode`）。
  - 设置 `period.pattern`（例如 `yyMMdd`，D51）只改变输出文本格式，存储 key 与 `GroupedId.period()` 仍保持预设格式（`yyyyMMdd`）。见[周期号段编解码配置](../../reference/config/generators.md)。

```yaml
cosid:
  generators:
    bill:
      strategy: periodic-segment
      store: db
      period: YEAR_MONTH_DAY
      zone: Asia/Shanghai
      seal-after: 2d
      codec:
        - date-prefix: { delimiter: "-" }
        - radix: { radix: 10, width: 6, pad-start: true }   # 20261027-000042
```

使用统一的文本 API `runtime.text("bill").get()` 生成格式化文本，或用 `runtime.get("bill", GroupedCodec.class).encode(id)` 手动编码 `GroupedId`，也可以让 `@CosId` 自动填充 `String` 字段。
