# 04 号段:区间预留与本地发放

## 1. 契约

```java
public record Range(long start, long end) {}           // [start, end),end > start

public interface RangeStore extends AutoCloseable {
    /** 原子预留 [start, start + size);key 不存在时以 initialOffset 创建(第一个区间从 initialOffset 开始)。key 已封存时抛 RangeSealedException。 */
    Range reserve(String key, long size, long initialOffset);
    /** 可选:封存 key。封存后 reserve 永远失败,key 的值保留。不支持时返回 false。 */
    default boolean seal(String key) { return false; }
}
```

不变式(TCK 验证):

| # | 不变式 |
|---|---|
| S1 | 同一 key 的所有 `reserve` 结果两两不相交,且按完成顺序严格递增 |
| S2 | key 不存在时,第一个区间的 `start == initialOffset`;并发首次创建只有一个生效 |
| S3 | 返回值即权威,客户端从不推断区间边界 |
| S4 | 允许间隙(超时、进程退出、区间过期丢弃),绝不重复(D19) |
| S5 | 值域 `[0, Long.MAX_VALUE)`;溢出时抛出 `RangeExhaustedException`,不回绕 |
| S6 | 已封存的 key 永远不会被重建,运行时代码中不存在物理删除 key 的路径 |

key 命名:`{namespace}/{generator}`;周期号段为 `{namespace}/{generator}/{period}`。

## 2. SegmentGenerator

```java
public final class SegmentGenerator implements IdGenerator, AutoCloseable {
    public SegmentGenerator(String name, String key, RangeStore store, BatchPolicy policy,
                            Executor refillExecutor, TimeSource time, GeneratorListener listener);
    public long generate();
    public void close();
}

// D39:final class + builder(无 public 构造器,访问器同名,另有 DEFAULT 常量)
public final class BatchPolicy {
    public long step();                           // 默认 100;单次预留的最小规模
    public long initialOffset();                  // 默认 1(不发 0,与 4.x 一致;IdFiller 把 0 视为未设置)
    public Duration lookahead();                  // 默认 1s;手里的余量希望撑多久;ZERO 表示不预取(等价 4.x DefaultSegmentId)
    public long maxBatch();                       // 默认 max(step × 1000, 2^20) 向上取整到 step 的倍数(BatchPolicy.defaultMaxBatch);必须是 step 的整数倍
    public Duration reserveTimeout();             // 默认 3s;调用方同步等待补充的上限
    public Optional<Duration> rangeTtl();         // 默认不设;对应 4.x segment ttl:区间取得后超过该时长未用完则丢弃
    public static Builder builder();
    public BatchPolicy withStep(long step);
    public BatchPolicy withLookahead(Duration lookahead);
}
```

- 预留规模 = `min(maxBatch, roundUpToStep(速率估计 × lookahead))`,且不小于 `step`。按**时间预算**自适应,速率按不少于 `lookahead` 的观察窗口度量并随空闲时长指数衰减,短时突发不会放大为整秒预留,重启后不会一次烧掉大量号段。
- `rangeTtl` 让多实例下的 ID 保持"趋势递增"(4.x 的 ttl 能力)。只有设置了它才启用带过期检查的游标实现,未设置时热路径没有额外开销。

### 2.1 内部结构

```
current : volatile RangeCursor            // RangeCursor = (volatile long next, long end);设了 rangeTtl 时是 ExpiringRangeCursor(另有 expiresAtMillis,毫秒)
ready   : ArrayDeque<RangeCursor>        // 受 switchLock 保护,只在切换区间时访问
inflight: CompletableFuture<Void>        // 单飞:任意时刻至多一个 reserve 在途(refilling + refillDone),只用于唤醒等待者
CLOSED  : RangeCursor(next = 0, end = Long.MIN_VALUE)   // 终止哨兵
```

热路径,**只读一次 `current`**:

```
c = current
v = c.take()                                       // next 上一次 getAndAdd
if v < c.end: return v                             // 一次原子加,无锁,无分配
return slowPath(c)
```

慢路径(只在区间用尽、过期或关闭时进入):

```
switchLock.lock()
  if current == CLOSED: unlock; throw IllegalStateException
  if current != c: unlock; 重试热路径                // 已被其他线程切换
  if ready 非空: current = ready.poll()
  maybeRefill()                                    // 余量低于 lookahead 预算时发起单飞补充
  f = (ready 为空 且 current 已用尽) ? ensureInflight() : null
switchLock.unlock()
if f != null: 在锁外等待 f,最多 reserveTimeout
              失败或超时 → 抛出 RangeUnavailableException(cause)
重试热路径
```

- **锁从不包住 I/O**:`reserve` 在 `refillExecutor` 上执行,完成回调中短暂加锁把区间放入 `ready`。
- 补充失败由慢路径驱动重试:失败后记录 `retryAfter`(100ms 起倍增,上限 5s),在此之前慢路径不会再次发起补充,直接抛出 `RangeUnavailableException`,避免重试风暴。
  每次失败都会通知 `listener.onRefillFailed`。
- 超时的 `reserve` 不取消已提交的区间:它的结果到达后照常放入 `ready`;只有调用方的等待会超时。
- `refillExecutor` 默认是虚拟线程执行器,由 `CosIdRuntime` 创建并关闭。
- 等待者接手:没有余量的调用方若发现在途预留尚未被执行器取走,会在锁外亲自执行它(仍是单飞)。亲自执行的调用方只受存储超时约束,
  因此装配时要求存储 `timeout ≤ reserveTimeout`;执行器拒绝任务时调用方仍可自行预留。
  亲自预留的调用方直接拿走区间的第一个值(`range.start()`,R1-core-04),只有 `[start + 1, end)` 非空时才放入 `ready`,不必再经过一次游标。
- 每个返回的区间都与 `highWater`(已收到的最大值)比较,与之前的区间重叠即拒绝(视为补充失败),防止存储回退造成重号。
- 慢路径先 `tryLock`,拿不到时短暂自旋等待其他线程完成切换;切换本身只在 `switchLock` 内进行。
- 就绪队列按当前批大小(受 `maxBatch` 上限约束)补充,余量低于一批时发起单飞补充,确保 `maxBatch` 能可靠封顶内存中的预留量。
- `close()`:`current = CLOSED`,取消在途补充,丢弃 `ready`(S4 允许)。此后热路径必然进入慢路径并抛出 `IllegalStateException`,热路径不需要额外检查。

## 3. 周期号段(D5)

```java
public interface Period {                        // 预设:YEAR、YEAR_MONTH、YEAR_MONTH_DAY,可自定义
    String keyOf(Instant instant, ZoneId zone);  // "2026"、"202610"、"20261026"
    Instant endOf(String key, ZoneId zone);
}

public final class PeriodicSegmentGenerator implements AutoCloseable {
    public PeriodicSegmentGenerator(String name, String key, Period period, ZoneId zone, RangeStore store,
                                    BatchPolicy policy, PeriodicPolicy periodic, Executor refillExecutor,
                                    TimeSource time, GeneratorListener listener);
    public GroupedId generate();                 // GroupedId(period, value)
}

// D39:final class + builder(另有 DEFAULT 常量)
public final class PeriodicPolicy {
    public Duration prewarm();                    // 默认 1min:距期末不足该时长时预热下一期
    public Optional<Duration> sealAfter();        // 默认 empty = 不封存;设置后,期末 + sealAfter 时封存旧期 key(建议 ≥ 1 天)
    public static Builder builder();
}

public record GroupedId(String period, long value) {}

public interface GroupedCodec {
    String encode(GroupedId id);
    GroupedId decode(String text);
    static GroupedCodec datePrefix(String delimiter, IdCodec valueCodec);   // 例如 "20261026" + Radix.of(10, 6, true)
    static GroupedCodec datePrefix(Period period, String pattern, String delimiter, IdCodec inner,
                                   UnaryOperator<IdCodec> outer);           // 期号按 pattern 书写,如 "261026"(D51)
}
```

- 内部最多持有两个 `SegmentGenerator`:当前期与下一期,存储 key 为 `{key}/{period}`。距期末不足 `prewarm` 时创建并预热下一期,跨期时热路径不需要同步访问存储。
- 期满后关闭旧期生成器。封存旧期 key 只在 `期末 + sealAfter` 之后进行。时钟落后的实例若仍访问已封存的旧期,会得到 `RangeSealedException`,即宁可失败也不重号(S6)。
  物理清理只能通过运维命令 `cosid-migration purge --before <period>` 离线进行。
- 区间与游标完全不感知时间,周期逻辑只存在于本类。
- 4.x 的 `group-prefix` 两种写法都能表达(#1336,沿用 4.x 的真实语义):
  - `before-prefix=true`(4.x 默认):文本为"业务前缀 + 期间 + 值";`false`:期间在最前。
  - `enabled=false`:文本不含期间。此时无法从文本反解期间,`decode` 抛 `UnsupportedOperationException`(4.x 同样无法反解)。
  - 还有 `GroupedCodec.datePrefix(Period, delimiter, value)`:空分隔符时按期间长度反解。
- 期号的文本格式(D51,#1501):4.x 的 `group.pattern` 同时决定存储 key 和文本,5.0 把两者分开。
  - 存储 key、`GroupedId.period()`、`purge --before` 与迁移的 key 映射一律用预设格式,两位年份之类的写法不进入存储。
    因此改 `pattern` 不改存储 key,序号照常延续;只是文本变了,`decode` 只认当前的 `pattern`。
  - `GroupedCodec.datePrefix(Period, pattern, delimiter, inner, outer)`(规格 `GroupedCodecSpec.FormattedDatePrefix`,配置 `period: { pattern }`)只改变文本:
    编码时把预设 key 按 `pattern` 重写,每个期只算一次;解码时按 `pattern` 严格解析,再换回预设 key。
  - 约束:只适用于预设期间(自定义 `Period` 的 key 无从解析,构造时报错)。`pattern` 必须与期间同粒度(`YEAR_MONTH_DAY` 须含年、月、日,且不含更细的字段),
    按 `ResolverStyle.STRICT` 与 `Locale.ROOT` 处理,`y` 按公历年 `u` 读,两位年份 `yy` 读作 2000–2099。
  - 解码:`pattern` 定长时(如 `yyMMdd`)按长度切分,分隔符可以为空;不定长时需要非空分隔符,否则 `decode` 抛 `UnsupportedOperationException`。

## 4. 删除项

`IdSegmentDistributor`(及其 12 个方法)、`AbstractIdSegmentDistributor`、`IdSegmentDistributorDefinition/Factory`、
`IdSegment`、`DefaultIdSegment`、`MergedIdSegment`、`IdSegmentChain`、`DefaultSegmentId`、`SegmentChainId`、
`PrefetchWorker*`、`AffinityJob`、`grouped/*`、`StringSegmentId`、`CountedSegmentId`、`NextIdSegmentExpiredException`。
