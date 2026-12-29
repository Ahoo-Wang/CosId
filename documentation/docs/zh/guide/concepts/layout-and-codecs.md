# 布局与编解码器

CosId 在构造上将**ID 生成**与**文本编码**彻底分离。生成器产出原始的 `long`、`IdParts` 或 `GroupedId`，完全不感知文本格式；**编解码器**负责把值转成文本并反向解码。由于生成与编码解耦，对生成器做包装、计数或检查永远不会静默改变它的文本形态。

```mermaid
flowchart LR
    G["生成器：long / IdParts / GroupedId"] --> B["基础编解码器：radix / friendly / custom"]
    B --> D1["装饰层：date-prefix / prefix / suffix"]
    D1 --> T["文本 ID（可通过 decode 还原）"]
```

```java
@FunctionalInterface
public interface IdGenerator { long generate(); }

public interface IdCodec {
    String encode(long id);
    long decode(String text);
    default IdCodec withPrefix(String prefix) { ... }
    default IdCodec withSuffix(String suffix) { ... }
}

public record StringIdGenerator(IdGenerator ids, IdCodec codec) {
    public String generate() { return codec.encode(ids.generate()); }
}
```

## Layout：位运算的唯一真相来源

`Layout` 是 Snowflake 类 ID 所有位运算的唯一归属：从高位到低位依次为 `time | node | seq`。打包、解包、JS 安全检查以及 `Friendly` 格式化都读取同一个 `Layout`，因此位宽与掩码永远不会互相矛盾。

<p align="center"><img src="/assets/design/Snowflake-identifier.png" alt="Snowflake 布局"/></p>

```java
public record Layout(Instant epoch, ChronoUnit unit, int timeBits, int nodeBits, int seqBits, long seqResetThreshold) {
    public static final int LONG_BITS = 63;
    public static final int JS_SAFE_BITS = 53;
    public static final Instant COSID_EPOCH = Instant.ofEpochMilli(1577203200000L);

    public static long defaultSeqResetThreshold(int seqBits);   // 2^(seqBits - 1) - 1
    public long pack(long time, int node, long seq);            // 至多 63 位的布局
    public IdParts unpack(long id);                             // 至多 63 位的布局
    public int totalBits();
    public boolean isJsSafe();                                  // totalBits <= 53
    public static boolean isJsSafe(long id);
    public Layout withNodeBits(int nodeBits);
}

public record IdParts(long time, int node, long seq) {
    public Instant instant(Layout layout);
}
```

| 预设 | Epoch | 单位 | time / node / seq | 总位数 | 说明 |
|---|---|---|---|---|---|
| `SNOWFLAKE_MS`（默认） | 2019-12-24T16:00:00Z（`1577203200000`） | ms | 41 / 10 / 12 | 63 | 4.x 默认值（D16）：迁移后 ID 数值保持连续 |
| `SNOWFLAKE_S` | 同上 | s | 31 / 10 / 22 | 63 | |
| `JS_SAFE_MS` | 同上 | ms | 41 / 3 / 9 | 53 | 可精确放进 JavaScript 的 `number`；最多 8 个槽位 |
| `JS_SAFE_S` | 同上 | s | 31 / 3 / 19 | 53 | |
| `COSID_80` | Unix epoch（`Instant.EPOCH`） | ms | 44 / 20 / 16 | 80 | 80 位 CosId：仅文本/部分形式，通过 `PartsCodec` 输出 |

- 布局在构建时校验：`timeBits` 位于 `1..63`，`nodeBits` 位于 `0..31`，`seqBits` 位于 `1..62`，`seqResetThreshold` 位于 `[0, 2^seqBits - 1]`，`unit` 为 `MILLIS` 或 `SECONDS`（秒级 epoch 必须是整秒）。对超过 63 位的布局调用 `pack` 或 `unpack` 会抛出 `IllegalStateException`。
- **node 位必须覆盖机器号槽位。** 时间型生成器使用其 machine（默认 machine 或[命名 machine](slot-lease.md#命名-machine)）的槽位发号，节点号为 `slot-offset + slot`；除非每个时间型生成器都满足 `slot-offset + 2^bits <= 2^nodeBits`，否则启动失败。因此 `JS_SAFE_*`（3 个 node 位）需要 `machine.leased.bits: 3` 或更小。
- `seqResetThreshold` 保留了 4.x 的低位打散：每个新的时间单位都会从 `lastSeq + 1` 继续计数，直到 `lastSeq >= seqResetThreshold`（默认为序列范围的一半）才归零，使低并发下 ID 对小除数取模时分布均匀。
- 在 Spring 中，`layout` 指定预设，`epoch`、`unit`、`time-bits`、`node-bits`、`seq-bits`、`seq-reset-threshold` 覆盖其字段。`cosid80` 生成器只接受 `COSID_80` 并允许覆盖位宽与 `seq-reset-threshold`，同时固定使用 Unix epoch 与毫秒，且要求 `timeBits + seqBits <= 63`（D36）。

### TimeBasedGenerator

一个类发出所有租用或静态时间型 ID，适用于任意布局；4.x 需要为每种单位和编码各写一个类，外加多层装饰器链。

```java
public final class TimeBasedGenerator implements IdGenerator, PartsIdGenerator, AutoCloseable {
    public String name();
    public long generate();            // 至多 63 位的布局
    public IdParts nextParts();        // 任意布局，包括 COSID_80
    public Layout layout();
    public int slot();                 // 当前绑定的槽位
    public int node();                 // slot + nodeOffset（写入 ID 的节点号）
    public long lastIssuedMillis();    // close() 返回后为精确值
    public void close();
}
```

发出一个 ID 在 `TimeSequencer` 中只是一段很短的临界区：读取当前 `SlotBinding` 与时间、检查时间戳是否落在 `(floor, ceiling]` 内、推进序列并以 release 语义发布。**所有等待与所有监听器回调都发生在锁外**（等待越过 `floor`、序列耗尽、时钟回拨，或在 `ceiling` 处等待续约），这使 5.0 在 16 线程下与 4.x 持平且不发生锁护航（D25）。

### 时钟回拨

`ClockRegressionPolicy(borrowUpTo, waitUpTo)`，默认 `5ms` / `1s`：

| 时钟回拨了 | 生成器动作 |
|---|---|
| 不超过 `borrowUpTo` | 继续在最后一个时间单位上发号（"借用"未来） |
| 不超过 `waitUpTo` | 释放锁并等待时钟追上 |
| 更多 | 抛出 `ClockBackwardsException` |

`ClockRegressionPolicy.FAIL`（`0ms` / `0ms`）立即失败。`waitUpTo` 同时也限定了生成器触及槽位窗口 `ceiling` 时等待租约续约的最长时间，超时则抛出 `SlotWindowExceededException`。这些策略均不影响跨实例唯一性：跨实例唯一性严格由[槽位租约](slot-lease.md)的时间窗口保证。

## 免协调时间型 ID：UUIDv7

如果希望无需任何存储、机器号槽位或租约即可获得按时间有序的标准 UUID，CosId 提供 `UuidV7Generator`（D46，RFC 9562 §5.7 与 §6.2 方法 1）：

```java
public final class UuidV7Generator implements Supplier<String> {
    public String name();
    public UUID generateUuid();        // 版本 7、variant 2；单实例内严格递增
    public String generate();          // 规范 36 字符小写文本
    public String get();               // 委托给 generate()
}
```

- **位布局（128 位）：** 48 位 Unix 毫秒时间戳 + 4 位版本号（`7`）+ 16 位单调计数器（`rand_a` 12 位 + `rand_b` 高 4 位）+ 2 位变体（`0b10`）+ 58 位随机数。
- **无锁单调热路径：** 将 `(millis << 16) | counter` 打包进单个 `AtomicLong`。每个新毫秒把计数器初始化为小于 `2^15` 的随机值，保证单实例每毫秒至少可发 **32,768 个 ID** 而无需向下一毫秒借位。发生时钟回拨时，生成器在最后时间戳上继续递增计数器直至时钟追上。时间戳超过 48 位（公元 10889 年）时抛出 `TimeOverflowException`。
- **免协调的概率唯一性：** 跨实例唯一性依靠随机计数器起点与 58 位随机数，无需存储或槽位租约。由于随机位来自 `ThreadLocalRandom`，UUIDv7 **保证唯一，但不具备密码学不可预测性**：切勿用作密钥或 Bearer 令牌。

## 编解码器

| 编解码器 | 文本 | 说明 |
|---|---|---|
| `Radix.of(radix, width, padStart)` | 2–62 进制（`0-9A-Za-z`） | 10、36、62 进制共用一个类；`decode` 会校验溢出。`Radix.of(62, 11, true)` 等价于 4.x 的 `Radix62IdConverter.PAD_START` |
| `Friendly.of(layout, zone, padStart)` | `yyyyMMddHHmmssSSS-node-seq` | 用于时间型 `long` ID；时区始终显式指定；`padStart` 将 node 与序列补齐到布局宽度 |
| `withPrefix`、`withSuffix` | `O` + 文本 | `IdCodec` 的默认方法；`decode` 会校验并剥离前后缀 |
| `DatePrefix.of(pattern, delimiter, source)` | `20261027-` + 文本 | 描述日期前缀；`apply(inner, zone, time, layout)` 将其套在 `IdCodec` 上。`source = ID_TIME`（仅时间型）或 `NOW`（注入的 `TimeSource`） |
| `PartsCodec.radix(layout, radix)`、`PartsCodec.friendly(layout, zone[, padStart])` | 80 位 CosId 文本 | 各部分定宽（`friendly` 默认 `padStart = true`），因此文本排序与 ID 一致 |
| `GroupedCodec.datePrefix(...)`、`GroupedCodec.valueOnly(valueCodec)` | `20261027-000042` | 周期号段：周期前缀、自定义 `pattern`（D51）、业务前缀在前，或仅输出值 |
| 自定义 `IdCodec` | | 按类名或 Spring Bean 名解析（`custom`） |

在配置中，编解码器是一个**有序列表**，按书写顺序依次应用。第一项将 ID 转为文本（`radix`、`friendly` 或 `custom`）；未指定时为十进制。其后各项（`prefix`、`suffix`、`date-prefix`）对文本进行包装：

```yaml
cosid:
  generators:
    order:
      strategy: segment
      store: db
      codec:
        - radix: { radix: 62 }                                          # 1. 62 进制
        - date-prefix: { pattern: yyMMdd, delimiter: "", source: NOW }  # 2. 261027qZ
        - prefix: "O"                                                   # 3. O261027qZ
    trace:
      strategy: snowflake
      codec:
        - friendly: { zone: "+08:00" }                                  # 20261027153012123-0003-0017
    token:
      strategy: cosid80
      codec:
        - radix: { radix: 62 }                                          # 单个 radix（62 或 36）或 friendly 项
```

所有标准编解码器都是可逆的：`codec.decode(text)` 还原 ID（`GroupedCodec.valueOnly` 或无分隔符的非定长自定义周期除外），`layout.unpack(id)` 还原 `IdParts`，取代了 4.x 的 `SnowflakeIdStateParser`。

### friendly 文本与夏令时

friendly 文本将本地墙钟时间格式化为**不带 UTC 偏移量**的字符串，与 4.x 保持一致。当时区把时钟往回拨（例如夏令时结束）时，有一小时的本地时间（豪勋爵岛为半小时）会出现两次，**同一节点的两个不同 ID 可能产出完全相同的文本**：在 `America/New_York`，2026 年 11 月 1 日 `05:14:35.606Z` 与 `06:14:35.606Z` 发出的 ID 都会格式化为 `20261101011435606-…`。`decode` 会把歧义文本解析为较早的时刻，从而把第二次经过该小时的 ID 解码成另一个 ID。

启动时，`RuntimePlan` 会从当前时间前 24 小时起扫描该时区的 `ZoneRules`，检查是否存在正在发生或未来的时间重叠（overlap）转换：

| 使用场景 | 时区今后还会回拨时的行为 |
|---|---|
| `cosid80` 配 `friendly` | 文本*就是* ID，因此运行时**拒绝启动**（抛出 `CosIdException`）；错误信息会指出下一次回拨时刻，以及该时区主机应设置的固定偏移量 |
| `snowflake` 配 `friendly` | 照常启动（数值 `long` ID 仍然唯一）并记录一条 `WARN`。文本本身**不**唯一，切勿将其用作只存文本场景的键（带 `@CosId` 的 `String` 字段、Activiti、Flowable、Axon 或 `cosid-server` 的 `/strings`） |
| `Friendly.of`、`PartsCodec.friendly`、`@AsString(codec = Codec.FRIENDLY)`、`CodecSpec.Custom` / `Instance` | 运行时不检查：由应用自行负责选择安全时区 |

不设置 `zone` 时，Spring 使用主机系统时区。UTC、固定偏移量（`"+08:00"`、`"+02:00"`）以及不再实行夏令时的时区（如 `Asia/Shanghai`）没有未来的重叠转换，可以正常启动。即便如此，`cosid80` 仍建议显式使用固定偏移量：具名时区规则取决于 JDK 的 `tzdata` 数据，后续更新可能会改变其行为（[详情](../../reference/config/generators.md#friendly-的时区)）。

这项检查针对单个运行时独立执行。对于 `cosid80` 配 `friendly` 以及仅以 friendly 文本作为键的 `snowflake`，**共用同一个机器命名空间的运行时必须配置相同的 `zone`**：当槽位从 `Asia/Shanghai` 实例迁移到 `UTC` 实例时，本地时间会倒退八小时，可能与之前发出的文本发生冲突。跨实例之间没有任何自动校验——请始终显式配置 `zone`，不要依赖主机默认时区。

要从夏令时时区安全迁移，请改用**固定偏移量**，并取**该时区一年中最大的偏移量**（即夏令时偏移量）：`Europe/Berlin` 用 `"+02:00"`，`America/New_York` 用 `"-04:00"`，`Australia/Sydney` 用 `"+11:00"`。这样文本里的本地时间绝不会后退。选用更小的偏移量（对 UTC 以东的时区，如 `Europe/Berlin`，UTC 就是更小的偏移量）会让本地时间倒退，从而与最近几小时发出的 ID 冲突。如果此前各主机在不同时区发过 ID，请取其中最靠东（最大）的偏移量（选 `"-04:00"` 而非 `"-07:00"`），并且在启动新偏移量实例前先停止所有旧时区实例，避免旧时区实例接管槽位导致本地时间回退。对于尚未发出过任何文本的新系统，直接使用 `UTC` 即可。

切换之前写出的文本仍必须使用原时区解码：若用夏令时固定偏移量去解冬令时文本，时间会早一小时，对 `snowflake` 而言会解出另一个 ID（[切换详情](../../reference/config/generators.md#friendly-的时区)）。

## 小工具

`IdGenerators` 提供轻量的组合函数，取代 4.x 的工具类：

| 4.x | 5.0 |
|---|---|
| `IntegerIdGenerator` | `IdGenerators.toInt(ids)`：一个 `IntIdGenerator`，超过 `Integer.MAX_VALUE` 时抛出 `IdOverflowException` |
| `UncertaintyIdGenerator` | `IdGenerators.uncertain(ids, bits, random)`：追加 `bits`（`1..62`）位随机低位，溢出时抛出 `IdOverflowException` |
| `AtomicLongGenerator`、`UuidGenerator` | `IdGenerators.local()`、`IdGenerators.uuid()`（随机 v4 文本）；需要按时间有序的 UUID 时使用 [`uuidv7`](../../reference/config/generators.md#uuidv7) 策略 |
| `LazyIdGenerator` | `IdGenerators.lazy(() -> runtime.generator("order"))` |
| `SafeJavaScriptSnowflakeId` | `Layout.JS_SAFE_MS` / `Layout.JS_SAFE_S` |
