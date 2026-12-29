# 运行时

`CosIdRuntime` 是整个生态中**唯一的注册中心**与**唯一的生命周期所有者**。Spring Boot、`cosid-server`、`cosid-migration` 与纯 Java 代码都构建同一套不可变的 `RuntimeSpec`（配置）与 `RuntimeOptions`（配置之外的协作者），并交给 `CosIdRuntime.start(spec, options)` 启动。不存在全局单例：单个 JVM 可以运行多个相互隔离的运行时，各自拥有独立的 incarnation。

```mermaid
flowchart LR
    S["RuntimeSpec + RuntimeOptions"] --> V["1. 整体校验 (RuntimePlan)"]
    V --> O["2. 打开被引用的存储"]
    O --> L["3. 启动被选中的 machine（获取槽位）"]
    L --> G["4. 创建已启用的生成器"]
    G -.->|"close() 严格逆序关闭"| C["停止生成器 -> 携带 lastIssued 释放租约 -> 关闭存储 -> 关闭自建执行器"]
```

```java
RuntimeSpec spec = RuntimeSpec.builder("order-service")       // 命名空间
    .store("db", StoreSpec.builder("jdbc").build())
    .machine(MachineSpec.Leased.builder("db").build())         // 默认 machine
    .machine("global", MachineSpec.Leased.builder("db")        // 命名 machine（D37）
        .namespace("global-ids").slotOffset(1024).build())
    .generator("default", GeneratorSpec.Snowflake.builder().build())
    .generator("token", GeneratorSpec.CosId80.builder().machine("global").build())
    .generator("order", GeneratorSpec.Segment.builder("db").build())
    .build();

public final class CosIdRuntime implements AutoCloseable {
    public static CosIdRuntime start(RuntimeSpec spec, RuntimeOptions options);
    public String namespace();
    public IdGenerator generator(String name);              // snowflake、segment、custom
    public StringIdGenerator stringGenerator(String name);  // 仅 long ID 加其编解码器
    public Supplier<String> text(String name);              // 任意策略的文本 ID，含 cosid80 与 uuidv7
    public PeriodicSegmentGenerator periodic(String name);
    public <T> T get(String name, Class<T> type);           // TimeBasedGenerator、SegmentGenerator、UuidV7Generator、PartsCodec、GroupedCodec、IntIdGenerator 等
    public OptionalLong generated(String name);             // 开启 countGenerated 后有值
    public Map<String, GeneratorInfo> describe();
    public Optional<SlotLease> slot();                      // 默认 machine 的租约
    public Optional<SlotLease> slot(String machine);        // 命名 machine（或 "default"）的租约
    public Set<String> machines();                          // 按名字排序的已启动 machine
    public IdFiller filler();
    public void close();
}
```

::: tip 文本 ID：优先使用 `text(name)`
`text(name)` 提供**所有**策略的文本 ID：`long` ID 经编解码器编码、80 位 CosId、周期号段以及 UUIDv7。`stringGenerator(name)` 只适用于 `long` 生成器：对 `cosid80`、`periodic-segment` 或 `uuidv7` 调用会抛出 `NoSuchElementException`（提示 "issues no long ids; use text(name) for its text"）。
:::

- **返回对象的所有权：** 通过 `get(name, type)` 获取的任何对象都归运行时所有——即使其类型实现了 `AutoCloseable`，也切勿手动调用 `close()`。所有生命周期均由 `runtime.close()` 统一管理。
- **计数语义（`generated(name)`）：** 开启 `RuntimeOptions.countGenerated` 后，运行时会统计通过 `generator`、`stringGenerator`、`text(name)`、按接口类型调用的 `get`、`filler()` 以及 `UuidV7Generator`（包括具体类型）发出的所有 ID；通过 `get` 或 `periodic(name)` 直接获取的具体 `TimeBasedGenerator`、`SegmentGenerator`、`PeriodicSegmentGenerator` 视图不计入。

## Spec

每个 spec 都用 `builder(<必填项>)` 构造，其余字段有默认值。`RuntimeSpec.toBuilder()` 可派生修改后的副本（包括 `removeGenerator(name)`）。

| Spec | 必填 | 可选（默认值） |
|---|---|---|
| `StoreSpec`：一个存储；`type` 选择 `StoreProvider` | `type` | `timeout`（`2s`）、`option(k, v)`、`options(map)` |
| `MachineSpec.Leased`：从存储租用的槽位 | `store` | `bits`（`10`）、`ttl`（`30s`）、`tolerance`（`1s`）、`acquireTimeout`（等于 `ttl`）、`slotOffset`（`0`）、`preferredSlot`、`ownerKey`、`namespace`（运行时的命名空间） |
| `MachineSpec.Static`：由部署保证唯一的槽位 | `slot` | `bits`（`10`）、`stateFile`、`ahead`（`10s`）、`notBefore`、`namespace` |
| `GeneratorSpec.Snowflake`：时间型 `long` 生成器 | | `layout`（`SNOWFLAKE_MS`）、`regression`、`codec`、`machine`（`default`） |
| `GeneratorSpec.CosId80`：80 位 CosId，经 `PartsCodecSpec` 输出文本 | | `layout`（`COSID_80`）、`regression`、`codec`（radix 62）、`machine`（`default`） |
| `GeneratorSpec.Segment`：号段生成器 | `store` | `batch`、`codec` |
| `GeneratorSpec.PeriodicSegment`：周期号段 | `store`、`period`、`zone` | `batch`、`periodic`、`codec`（`"-"` 前缀） |
| `GeneratorSpec.Custom`：按名引用的自定义 `long` 生成器 | `reference` | `codec` |
| `GeneratorSpec.Instance`：直接传入的自定义 `long` 生成器实例 | `ids` | `codec` |
| `GeneratorSpec.UuidV7`：RFC 9562 UUIDv7（D46）；无需 machine、存储或编解码器 | | |
| `GeneratorSpec.Disabled(spec)`：已声明但不创建；调用时抛出 `GeneratorDisabledException`（D24） | `generator` | |

`Custom` 与 `Instance` 取代了 4.x 的 `IdGeneratorProvider.set(name, generator)`。`RuntimeOptions.generators` 负责解析 `Custom` 的引用（在 Spring 中为 Bean 名；找不到会启动失败）。运行时不拥有用户生成器——既不关闭也不续约——但与其他生成器一样通过 `generator`、`text`、`IdFiller`、`describe()`（策略为 `custom`）、`countGenerated` 与 `Disabled` 对外提供。依赖布局的编解码器（`CodecSpec.Friendly` 或 `source = ID_TIME` 的 `CodecSpec.DatePrefix`）不能用于 `Custom` 与 `Instance`。

machine：`machine(spec)` 设置默认 machine（`RuntimeSpec.DEFAULT_MACHINE = "default"`）；`machine(name, spec)` 声明一个[命名 machine](slot-lease.md#命名-machine)，时间型生成器通过 `machine(name)` 选用。只有被至少一个已启用生成器选中的 machine 才会启动。

名为 **`default`**（`RuntimeSpec.DEFAULT_GENERATOR`）的生成器取代了 4.x 的 *share*：在 Spring 中是主 bean，也是 `cosid-server` 的 `/ids` 端点不带名字时使用的生成器。

## 启动与关闭

1. **一次性整体校验（`RuntimePlan`）：** 收集所有问题并逐行一次性报告。校验内容包括跨后端可移植的 key/命名空间规则（`StoreKeys`：命名空间为 `1..100` 个 `A-Za-z0-9._:-` 字符，名称不含 `/`、空白或 ZooKeeper 非法字符，key 长度 `<= 255`）、未知存储或未知 `StoreProvider` 选项键、`slotOffset + 2^bits <= 2^nodeBits`、`store.timeout <= batch.reserveTimeout`、缺少 machine、重复的 machine 命名空间或重复的静态 `stateFile` 路径、未来 epoch，以及 `cosid80` 配 `friendly` 使用了会回拨的夏令时时区。`Disabled` 生成器不参与校验，也不会打开其存储或启动其 machine。
2. **打开存储：** 仅打开被已启用生成器或已启动 machine 引用的存储。
3. **启动 machine：** 先启动默认 machine，再按名字顺序启动命名 machine。
4. **创建生成器。**

任意一步失败都会回滚并关闭此前已打开的资源。`close()` 按严格逆序执行：生成器进入终止状态（每个时间型生成器返回其精确的最后时间戳），每个 machine 携带各自生成器的最大 `lastIssued` 释放租约，关闭存储，最后关闭运行时自建的执行器。

生成器集合在启动时固定（D17）。若需以编程方式增删或修改生成器，请在 `start` 之前变换 `RuntimeSpec`（在 Spring 中声明一个 `static @Bean` 的 `RuntimeSpecCustomizer`）。

## 存储

```java
public interface StoreProvider {
    String type();                                       // "jdbc"、"redis"、"mongo"、"zookeeper"、"remote" 或自定义
    default Set<String> options() { return Set.of(); }   // 支持的选项键；未知键会导致启动失败
    Store open(StoreConfig config);
}

public interface Store extends AutoCloseable {
    RangeStore ranges();
    SlotLeaseStore slots();
}

public final class StoreConfig {                         // 通过 StoreConfig.builder(name, type) 构造
    String name();
    String type();
    Duration timeout();                                  // 默认 2s
    Map<String, Object> options();
    Optional<Object> client();
}
```

Provider 通过 `ServiceLoader` 发现。`RuntimeOptions.storeProviders`（在 Spring 中为 `StoreProvider` bean）可补充 provider，并对同一 `type` 优先生效。配置的选项键会以宽松匹配方式对照 `StoreProvider.options()`（忽略大小写、`-` 与 `_`，因此 `init-schema` 与 `initSchema` 匹配同一键）；未知键会导致启动失败。`client` 用于传入已有连接对象（`DataSource`、Lettuce 客户端或连接、`MongoClient`、`CuratorFramework`）；未提供时，provider 根据 `options` 自行建连并随存储一同关闭。每个存储都以原生机制实现 `timeout`（JDBC 查询超时、Redis 命令超时、Mongo `timeoutMS`、Curator、HTTP）。

自定义后端实现 `RangeStore` 与 `SlotLeaseStore`，并通过[存储 TCK](../backends/test-suite.md) 验证。

## RuntimeOptions

| 选项 | 默认值 |
|---|---|
| `time` | `TimeSource.SYSTEM` |
| `executor` | 空：运行时创建一个虚拟线程执行器并负责关闭 |
| `listener` | `GeneratorListener.NOOP`：驱动[指标](../operations/monitoring.md) |
| `storeProviders` | 除 `ServiceLoader` 之外没有其他 |
| `clients` | 按存储名提供的已有客户端对象 |
| `hostResolver`、`port` | 推导所有者 key：`host:port`，无端口时为 `host:pid` |
| `codecs` | 解析 `CodecSpec.Custom`；默认按类名解析 |
| `generators` | 解析 `GeneratorSpec.Custom`；默认始终为空 |
| `countGenerated` | `false`：统计经运行时视图发出的 ID 数量（`generated(name)`），每个 ID 有少量开销 |

## 模块导出与 Java 类型兼容性

`cosid-core` 声明 JPMS 模块 `me.ahoo.cosid.core`（D12）：仅依赖 `org.slf4j`，声明 `uses me.ahoo.cosid.store.StoreProvider`，并严格导出 9 个公开 API 包（`me.ahoo.cosid`、`.accessor`、`.codec`、`.lease`、`.observe`、`.runtime`、`.segment`、`.store`、`.time`）。`me.ahoo.cosid.internal` 下的一切保持未导出。

公开类型只做向后兼容的增量演进（D39、D40）：

- **spec、选项与 SPI 值类型是带 builder 的 final class：** `RuntimeSpec`、`StoreSpec`、`MachineSpec.*`、除 `Disabled` 外的 `GeneratorSpec.*`、`BatchPolicy`、`PeriodicPolicy`、`RuntimeOptions`、`StoreConfig`、`SlotLease`、`AcquireResult.Acquired` 与 `GeneratorInfo`。通过 `builder(...)` 构造，通过 `toBuilder()` 或 `with*` 派生修改。它们没有 public 构造器；后续次版本只往 builder 中新增带默认值的可选字段，默认值与此前行为一致。
- **封闭值保持 record：** `Range`、`IdParts`、`GroupedId`、`Owner`、`Layout`、`ClockRegressionPolicy`、`StringIdGenerator`、编解码规格（`CodecSpec.*`、`PartsCodecSpec.*`、`GroupedCodecSpec.*`）、`AcquireResult.Exhausted` 与 `GeneratorSpec.Disabled`。它们的规范构造器与记录模式都属于 API 兼容承诺。
- **sealed 规格接口可在次版本新增变体：** `GeneratorSpec`、`MachineSpec`、`CodecSpec`、`PartsCodecSpec` 与 `GroupedCodecSpec`。在 `switch` 表达式中请保留 `default` 分支。`AcquireResult` 是封闭的。
- **不在兼容承诺内：** `me.ahoo.cosid.internal.*` 与 Spring 绑定记录 `CosIdProperties`（稳定承诺的是 `cosid.*` 属性键与默认值，而非绑定类本身）。

## 所有者 key

租用槽位的所有者 key 按如下优先级推导：若设置了 `machine.leased.owner-key` 则使用它；若已知端口（Spring 中为 Web 服务器端口）则为 `host:port`；否则为 `host:pid`。存在 Spring Cloud 的 `InetUtils` 时由它提供主机名。所有者 key 仅用于粘性选槽与可观测性——唯一性从不依赖它。

## describe()

`describe()` 取代了 4.x 的 15 个 `*Stat` 类：它按名称顺序返回 `Map<String, GeneratorInfo>`，携带每个生成器的 `strategy`、`store` 与按策略区分的 `details`（时间型生成器为扁平的布局字段 `epoch`/`unit`/`timeBits`/`nodeBits`/`seqBits` 以及 `lastIssuedMillis`、`slot`、`node`、`floor`、`ceiling`、`slotValid`、`machine`、`machineNamespace`；号段生成器为 `key`、`step`、`maxBatch`、`lookahead`、`reserveTimeout`、`batch`、`held`，周期号段再附加 `zone`、`prewarm`、`sealAfter`、`period`；`uuidv7` 为 `version`、`text`；`custom` 为 `class`；禁用时仅有 `disabled`）。发号计数单独通过 `generated(name)` 提供，不在 `details` 中。Spring Actuator 的 `cosid` 端点直接对外暴露 `describe()` 的结果。
