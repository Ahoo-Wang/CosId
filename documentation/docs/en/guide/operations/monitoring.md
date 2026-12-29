# Metrics and Health

When Spring Boot Actuator and Micrometer are on the classpath, `cosid-spring-boot-starter` automatically registers a
meter listener (`CosIdMeterListener`), a health indicator (`CosIdHealthIndicator`), and the `cosid` Actuator endpoint
(`CosIdEndpoint`). Without Spring, register a `GeneratorListener` in `RuntimeOptions` and inspect `runtime.describe()`
and `runtime.slot()`.

## Meters

`CosIdMeterListener` registers 19 `cosid.*` meters driven by `GeneratorListener` callbacks and runtime gauges, so the
hot ID-generation path never touches Micrometer. Only `cosid.generator.generated` counts individual IDs, and it is off
by default (`cosid.metrics.generated.enabled: true` turns it on). To disable all `cosid.*` meters (replacing 4.x
`cosid.metrics.enabled: false`), use Spring Boot's meter filter: `management.metrics.enable.cosid: false`.

| Meter | Type | Tags | Notes / 4.x name |
|---|---|---|---|
| `cosid.segment.reserve` | timer | `name` | Range reservation latency (`segment.fetch`) |
| `cosid.segment.refill.failures` | counter | `name`, `error` | `error` is exception simple class name (`segment.prefetch.failures`) |
| `cosid.segment.batch.resizes` | counter | `name`, `direction` (`up`, `down`) | Adaptive batch size changes (`segment.prefetch.expansions`) |
| `cosid.segment.batch` | gauge | `name` | Next reservation size; plain `segment` generators (`segment.prefetch.distance`) |
| `cosid.segment.held` | gauge | `name` | Remaining IDs in held ranges; plain `segment` generators (`segment.remaining`) |
| `cosid.sequence.exhausted` | counter | `name` | Waits for next time unit when sequence exhausts (`sequence.exhausted.wait`) |
| `cosid.clock.backwards` | summary (ms) | `name`, `action` (`borrow`, `wait`, `fail`) | Regression magnitude in milliseconds (`clock.backwards`, `clock.sync.wait`) |
| `cosid.machine.window.exceeded` | counter | `name` | Waits after hitting slot window ceiling |
| `cosid.machine.lease.acquired` | counter | `namespace`, `machine`, `reason` (`idempotent`, `preferred`, `sticky`, `lowest`) | Slot acquisitions (`machine.lease.acquired`) |
| `cosid.machine.lease.renewed` | counter | `namespace`, `machine` | Successful renewals |
| `cosid.machine.lease.released` | counter | `namespace`, `machine` | Clean releases on close |
| `cosid.machine.lease.renew.failures` | counter | `namespace`, `machine` | Failed renewals (`machine.lease.renew.failures`) |
| `cosid.machine.lease.lost` | counter | `namespace`, `machine` | Lost leases (`machine.lease.lost`) |
| `cosid.machine.lease.remaining` | time gauge (ms) | `namespace`, `machine` | `expiresAt - now` per started leased machine (`machine.lease.remaining`) |
| `cosid.machine.window.remaining` | time gauge (ms) | `namespace`, `machine` | `ceiling - now` per started leased machine |
| `cosid.machine.clock.skew` | time gauge (ms) | `namespace`, `machine` | Last skew reported by `onClockSkew` (`\|skew\| > tolerance / 2`) (`machine.clock.skew`) |
| `cosid.machine.owner.duplicates` | counter | `namespace`, `machine` | Duplicate live owner keys detected on acquire |
| `cosid.store.timeouts` | counter | `store`, `operation` | `reserve`, `seal`, `acquire`, `renew`, `release` (store timeout), or `reserve-wait` (caller waited past `reserve-timeout`, once per refill) (`call.timeouts`) |
| `cosid.generator.generated` | function counter | `name` | Registered only when `cosid.metrics.generated.enabled: true` (`generator.generated`) |

Key meter behaviors:

- **Bounded cardinality:** segment meters carry no per-key tag, so `periodic-segment` generators never create new time
  series as periods roll over.
- **Per-machine tagging:** lease-related `cosid.machine.*` meters carry both `namespace` and `machine` (`default` or the
  [named machine](../concepts/slot-lease.md#named-machines)). The three `TimeGauge` meters (`lease.remaining`,
  `window.remaining`, `clock.skew`) are registered once per started leased machine.
- **Generated counter scope:** `cosid.generator.generated` counts every view handed out by `CosIdRuntime` (`generator`,
  `stringGenerator`, `text(name)`, interface `get()`, and `IdFiller`), excluding concrete-type `get()` and
  `periodic(name)` (except `uuidv7`, which counts concrete calls too). Disabled generators are skipped.

### `cosid-server` meters

In addition to the meters above (when its own runtime has generators), `cosid-server` registers one counter for
defensive rejections:

| Meter | Type | Tag `reason` | HTTP status & meaning |
|---|---|---|---|
| `cosid.server.call.rejections` | counter | `busy` | `503` (`Retry-After: 1`) — bounded blocking pool (`cosid.server.blocking`) is full |
| `cosid.server.call.rejections` | counter | `too_many_keys` | `429` — client exceeded `cosid.server.limits.max-keys-per-namespace` |
| `cosid.server.call.rejections` | counter | `too_many_namespaces` | `429` — client exceeded `cosid.server.limits.max-namespaces-per-client` |

## Health

### Application indicator: `cosid`

Exposed at `/actuator/health/cosid` (switch: `management.health.cosid.enabled`):

- Returns `UNKNOWN` if `CosIdRuntime` is not yet available.
- Returns `DOWN` when any started machine has `lost: true` (lost its lease and has not re-acquired it) or any time-based
  generator reports `slotValid: false` (`valid: false`).
- Otherwise returns `UP`. When no time-based generator is enabled, no machine starts and details are empty.
- `details.machines` holds one entry per started machine (`default` and each
  [named machine](../concepts/slot-lease.md#named-machines)):
  - **Always present:** `namespace`, `slot`, `valid`, `lost`, `renewFailures` (consecutive count since last acquire or
    renew).
  - **Leased machines only:** `owner`, `fence`, `expiresAt`, `expiresInMillis`, `ceiling`, `windowRemainingMillis`.
  - **When a renewal failed:** `lastRenewError` (`<ExceptionClassName>: <message>`).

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

### Server indicator: `cosidServerStore`

In `cosid-server`, `StoreHealthIndicator` is registered as `cosidServerStore` and included in the default `readiness`
health group (`management.endpoint.health.group.readiness.include: readinessState, cosidServerStore`), leaving
`liveness` independent of the backing store:

- Probes the backing store with a single size-1 reservation on key `cosid-server/readiness` within a `2s` timeout.
- Runs at most one probe at a time on a dedicated daemon thread (`cosid-server-readiness`) and reuses the result for
  `1s`, preventing public health requests from flooding or stalling the store.
- Reports `DOWN` with an `error` detail containing only the exception simple class name (or `no answer within 2000ms`),
  never leaking hostnames or credentials.

## The `cosid` endpoint

| Request | Response | Error status codes |
|---|---|---|
| `GET /actuator/cosid` | `describe()`: map of every generator (`name`, `strategy`, `store`, `details`) | — |
| `GET /actuator/cosid/{name}` | Single generator description | `404` if `{name}` is unknown |
| `GET /actuator/cosid/{name}/long` | Generates a `long` ID (`snowflake`, `segment`, `custom`) | `404` unknown; `400` disabled or text-only strategy (`cosid80`, `periodic-segment`, `uuidv7`) |
| `GET /actuator/cosid/{name}/string` | Generates a text ID via `runtime.text(name)` (all strategies) | `404` unknown; `400` disabled |

Expose it with `management.endpoints.web.exposure.include: health,cosid`. It replaces 4.x's `cosid`, `cosidGenerator`,
and `cosidStringGenerator` endpoints.

::: warning Protect `/actuator/cosid` in production
`/long` and `/string` consume and emit real IDs. Restrict Actuator access to authenticated operators; `cosid-server`
enforces bearer authentication on `/actuator/cosid` and refuses to move Actuator to a separate `management.server.port`
while authentication is enabled.
:::

## Listening yourself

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

Implementation contract:

- **Thread-safe:** callbacks run concurrently on whichever thread performed the action (caller, refill executor, renewal
  task, or close thread).
- **Non-blocking:** no callback runs under a generator lock, but slow work on a caller thread delays ID generation and
  slow work on the renewal thread delays lease renewal. Record and return; offload slow I/O.
- **Not per-ID:** never invoked when issuing an ID from an already-held range or time unit—only on range switches,
  refills, waits, timeouts, and lease transitions.
- **Failure-isolated:** the runtime wraps listeners so exceptions thrown by a callback are logged and never fail ID
  issuance, refills, or renewals.

In Spring Boot, any `GeneratorListener` bean is automatically wired alongside `CosIdMeterListener` and
`CosIdHealthIndicator`.
