# 指标与健康检查

当 classpath 上存在 Spring Boot Actuator 与 Micrometer 时，`cosid-spring-boot-starter` 会自动注册指标监听器（`CosIdMeterListener`）、健康检查贡献者（`CosIdHealthIndicator`）以及 `cosid` Actuator 端点（`CosIdEndpoint`）。不使用 Spring 时，通过 `RuntimeOptions` 注册 `GeneratorListener`，并读取 `runtime.describe()` 与 `runtime.slot()`。

## 指标

`CosIdMeterListener` 基于 `GeneratorListener` 事件与运行时状态注册了 19 个 `cosid.*` 指标，热路径发号从不调用 Micrometer。只有 `cosid.generator.generated` 对单个 ID 计数，且默认关闭（设置 `cosid.metrics.generated.enabled: true` 开启）。要关闭全部 `cosid.*` 指标（取代 4.x 的 `cosid.metrics.enabled: false`），使用 Spring Boot 指标过滤：`management.metrics.enable.cosid: false`。

| 指标 | 类型 | 标签 | 说明 / 4.x 名称 |
|---|---|---|---|
| `cosid.segment.reserve` | timer | `name` | 号段预留耗时（`segment.fetch`） |
| `cosid.segment.refill.failures` | counter | `name`、`error` | `error` 为异常简短类名（`segment.prefetch.failures`） |
| `cosid.segment.batch.resizes` | counter | `name`、`direction`（`up`、`down`） | 自适应批量调整次数（`segment.prefetch.expansions`） |
| `cosid.segment.batch` | gauge | `name` | 下次预留大小；仅普通 `segment` 生成器（`segment.prefetch.distance`） |
| `cosid.segment.held` | gauge | `name` | 手头区间剩余 ID 数；仅普通 `segment` 生成器（`segment.remaining`） |
| `cosid.sequence.exhausted` | counter | `name` | 序列耗尽等待下一时间单位的次数（`sequence.exhausted.wait`） |
| `cosid.clock.backwards` | summary（ms） | `name`、`action`（`borrow`、`wait`、`fail`） | 时钟回拨幅度，单位毫秒（`clock.backwards`、`clock.sync.wait`） |
| `cosid.machine.window.exceeded` | counter | `name` | 到达槽位时间窗口 ceiling 后的等待次数 |
| `cosid.machine.lease.acquired` | counter | `namespace`、`machine`、`reason`（`idempotent`、`preferred`、`sticky`、`lowest`） | 槽位获取次数（`machine.lease.acquired`） |
| `cosid.machine.lease.renewed` | counter | `namespace`、`machine` | 租约续约成功次数 |
| `cosid.machine.lease.released` | counter | `namespace`、`machine` | 关闭时优雅释放次数 |
| `cosid.machine.lease.renew.failures` | counter | `namespace`、`machine` | 租约续约失败次数（`machine.lease.renew.failures`） |
| `cosid.machine.lease.lost` | counter | `namespace`、`machine` | 租约丢失次数（`machine.lease.lost`） |
| `cosid.machine.lease.remaining` | time gauge（ms） | `namespace`、`machine` | 每个已启动租用 machine 的 `expiresAt - now`（`machine.lease.remaining`） |
| `cosid.machine.window.remaining` | time gauge（ms） | `namespace`、`machine` | 每个已启动租用 machine 的 `ceiling - now` |
| `cosid.machine.clock.skew` | time gauge（ms） | `namespace`、`machine` | 最近一次 `onClockSkew` 上报的偏差（`\|skew\| > tolerance / 2`）（`machine.clock.skew`） |
| `cosid.machine.owner.duplicates` | counter | `namespace`、`machine` | 获取槽位时检测到重复存活 owner key 的次数 |
| `cosid.store.timeouts` | counter | `store`、`operation` | `reserve`、`seal`、`acquire`、`renew`、`release`（存储调用超时），或 `reserve-wait`（调用方等待补充超过 `reserve-timeout`，每次补充计一次）（`call.timeouts`） |
| `cosid.generator.generated` | function counter | `name` | 仅当 `cosid.metrics.generated.enabled: true` 时注册（`generator.generated`） |

关键指标行为：

- **有界基数**：号段指标不带 key 标签，因此 `periodic-segment` 滚动到新周期时不会新增指标序列。
- **按 machine 标记**：租约相关的 `cosid.machine.*` 指标同时带 `namespace` 与 `machine`（`default` 或[命名 machine](../concepts/slot-lease.md#命名-machine)）。三个 `TimeGauge`（`lease.remaining`、`window.remaining`、`clock.skew`）为每个已启动的租用 machine 各注册一份。
- **发号计数范围**：`cosid.generator.generated` 统计通过 `CosIdRuntime` 视图发出的所有 ID（`generator`、`stringGenerator`、`text(name)`、按接口类型调用的 `get()` 以及 `IdFiller`），不包含按具体类型调用的 `get()` 与 `periodic(name)`（`uuidv7` 例外，具体类型调用也会计数）。已禁用的生成器不注册。

### `cosid-server` 指标

除上述指标外（当服务端自身运行时配置了生成器时），`cosid-server` 还会注册一个保护性拒绝计数器：

| 指标 | 类型 | 标签 `reason` | HTTP 状态码与含义 |
|---|---|---|---|
| `cosid.server.call.rejections` | counter | `busy` | `503`（`Retry-After: 1`）——有界阻塞线程池（`cosid.server.blocking`）已满 |
| `cosid.server.call.rejections` | counter | `too_many_keys` | `429`——客户端超出 `cosid.server.limits.max-keys-per-namespace` |
| `cosid.server.call.rejections` | counter | `too_many_namespaces` | `429`——客户端超出 `cosid.server.limits.max-namespaces-per-client` |

## 健康检查

### 应用侧健康检查：`cosid`

暴露于 `/actuator/health/cosid`（开关：`management.health.cosid.enabled`）：

- 若 `CosIdRuntime` 尚未就绪，返回 `UNKNOWN`。
- 当任意已启动的 machine 处于 `lost: true`（丢失租约且尚未重新获取）或任意时间型生成器报告 `slotValid: false`（`valid: false`）时，返回 `DOWN`。
- 其余情况返回 `UP`。未启用任何时间型生成器时，不会启动 machine，详情为空。
- `details.machines` 为每个已启动的 machine（`default` 与各个[命名 machine](../concepts/slot-lease.md#命名-machine)）记录一项：
  - **始终存在**：`namespace`、`slot`、`valid`、`lost`、`renewFailures`（自上次获取或续约成功以来的连续失败次数）。
  - **仅租用 machine 存在**：`owner`、`fence`、`expiresAt`、`expiresInMillis`、`ceiling`、`windowRemainingMillis`。
  - **续约失败时存在**：`lastRenewError`（`<ExceptionClassName>: <message>`）。

```json
{
  "status": "UP",
  "details": {
    "machines": {
      "default": {
        "namespace": "order-service",
        "slot": 0,
        "valid": true,
        "owner": "app-7d9f:8080",
        "fence": 1,
        "expiresAt": 1793098633174,
        "expiresInMillis": 28124,
        "ceiling": 1793098634174,
        "windowRemainingMillis": 29124,
        "lost": false,
        "renewFailures": 0
      }
    }
  }
}
```

### 服务端健康检查：`cosidServerStore`

在 `cosid-server` 中，`StoreHealthIndicator` 注册为 `cosidServerStore`，并默认加入 `readiness` 健康检查组（`management.endpoint.health.group.readiness.include: readinessState, cosidServerStore`），而 `liveness` 不依赖后端存储：

- 在 `2s` 超时内对后端存储的 key `cosid-server/readiness` 执行一次步长为 1 的预留探测。
- 探测运行在独立的单线程守护执行器（`cosid-server-readiness`）上，同一时间最多执行一次，结果复用 `1s`，防止公开的健康检查请求压垮或阻塞存储。
- 失败时返回 `DOWN`，`error` 详情仅包含异常简短类名（或 `no answer within 2000ms`），绝不泄露主机地址或凭据。

## `cosid` 端点

| 请求 | 响应 | 错误状态码 |
|---|---|---|
| `GET /actuator/cosid` | `describe()`：所有生成器的映射（`name`、`strategy`、`store`、`details`） | — |
| `GET /actuator/cosid/{name}` | 单个生成器描述 | `{name}` 未知时返回 `404` |
| `GET /actuator/cosid/{name}/long` | 生成一个 `long` ID（`snowflake`、`segment`、`custom`） | 未知返回 `404`；已禁用或仅文本策略（`cosid80`、`periodic-segment`、`uuidv7`）返回 `400` |
| `GET /actuator/cosid/{name}/string` | 通过 `runtime.text(name)` 生成文本 ID（所有策略） | 未知返回 `404`；已禁用返回 `400` |

通过 `management.endpoints.web.exposure.include: health,cosid` 暴露该端点。它取代了 4.x 的 `cosid`、`cosidGenerator` 与 `cosidStringGenerator` 端点。

::: warning 在生产环境中保护 `/actuator/cosid`
`/long` 与 `/string` 会真实消耗并发出 ID。请仅向已认证的运维人员开放 Actuator；`cosid-server` 对 `/actuator/cosid` 强制执行 Bearer 认证，并在开启认证时拒绝将 Actuator 移到独立的 `management.server.port`。
:::

## 自行监听

```java
public interface GeneratorListener {
    default void onRangeReserved(String generator, String key, Range range, Duration latency) {}
    default void onRefillFailed(String generator, String key, Throwable error) {}
    default void onBatchResized(String generator, long oldSize, long newSize) {}
    default void onSequenceExhausted(String generator) {}
    default void onClockRegression(String generator, long backwardsMillis, String action) {}
    default void onWindowExceeded(String generator) {}
    default void onSlotAcquired(SlotLease lease, String reason) {}
    default void onSlotRenewed(SlotLease lease) {}
    default void onSlotRenewFailed(SlotLease lease, Throwable error) {}
    default void onSlotLost(SlotLease lease) {}
    default void onSlotReleased(SlotLease lease) {}
    default void onClockSkew(String namespace, long skewMillis) {}
    default void onDuplicateOwnerKey(String namespace, String ownerKey) {}
    default void onStoreTimeout(String store, String operation) {}
}
```

实现契约：

- **线程安全**：回调并发运行在执行该操作的线程上（调用线程、补充执行器、续约任务或关闭线程）。
- **非阻塞**：回调不在生成器锁内执行，但调用线程上的慢操作会拖慢发号，续约线程上的慢操作会延迟续约。请仅记录并快速返回，将耗时 I/O 交给其他线程。
- **非逐 ID 触发**：从手头号段或当前时间单位发号时从不触发，仅在区间切换、补充、等待、超时与租约变化时回调。
- **故障隔离**：运行时会包装监听器，回调抛出的异常仅记录日志，绝不影响发号、补充或续约。

在 Spring Boot 中，任何 `GeneratorListener` Bean 都会与 `CosIdMeterListener`、`CosIdHealthIndicator` 一同自动接入。
