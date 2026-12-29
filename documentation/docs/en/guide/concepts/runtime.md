# The Runtime

`CosIdRuntime` is the **one registry** and **one lifecycle owner** across the entire ecosystem. Spring Boot,
`cosid-server`, `cosid-migration` and plain Java all build the same immutable `RuntimeSpec` (configuration) and
`RuntimeOptions` (non-configuration collaborators) and pass them to `CosIdRuntime.start(spec, options)`. There is no
global singleton: one JVM can run multiple isolated runtimes, each with its own incarnation.

```mermaid
flowchart LR
    S["RuntimeSpec + RuntimeOptions"] --> V["1. Validate whole spec (RuntimePlan)"]
    V --> O["2. Open referenced stores"]
    O --> L["3. Start chosen machines (acquire slots)"]
    L --> G["4. Create enabled generators"]
    G -.->|"close() in exact reverse"| C["Stop generators -> Release leases (lastIssued) -> Close stores -> Close own executor"]
```

```java
RuntimeSpec spec = RuntimeSpec.builder("order-service")       // namespace
    .store("db", StoreSpec.builder("jdbc").build())
    .machine(MachineSpec.Leased.builder("db").build())         // default machine
    .machine("global", MachineSpec.Leased.builder("db")        // named machine (D37)
        .namespace("global-ids").slotOffset(1024).build())
    .generator("default", GeneratorSpec.Snowflake.builder().build())
    .generator("token", GeneratorSpec.CosId80.builder().machine("global").build())
    .generator("order", GeneratorSpec.Segment.builder("db").build())
    .build();

public final class CosIdRuntime implements AutoCloseable {
    public static CosIdRuntime start(RuntimeSpec spec, RuntimeOptions options);
    public String namespace();
    public IdGenerator generator(String name);              // snowflake, segment, custom
    public StringIdGenerator stringGenerator(String name);  // long ids with their codec only
    public Supplier<String> text(String name);              // text ids of any strategy, cosid80 and uuidv7 included
    public PeriodicSegmentGenerator periodic(String name);
    public <T> T get(String name, Class<T> type);           // TimeBasedGenerator, SegmentGenerator, UuidV7Generator, PartsCodec, GroupedCodec, IntIdGenerator, ...
    public OptionalLong generated(String name);             // when countGenerated is enabled
    public Map<String, GeneratorInfo> describe();
    public Optional<SlotLease> slot();                      // default machine's lease
    public Optional<SlotLease> slot(String machine);        // named machine's lease (or "default")
    public Set<String> machines();                          // started machines in name order
    public IdFiller filler();
    public void close();
}
```

::: tip Text ids: prefer `text(name)`
`text(name)` supplies text ids for **every** strategy: `long` ids through their codec, 80-bit CosId, periodic segments,
and UUIDv7. `stringGenerator(name)` applies only to `long` generators: calling it on `cosid80`, `periodic-segment`, or
`uuidv7` throws `NoSuchElementException` ("issues no long ids; use text(name) for its text").
:::

- **Ownership of returned objects:** anything returned by `get(name, type)` belongs to the runtime—never call `close()`
  on it even when its type implements `AutoCloseable`. `runtime.close()` manages every lifecycle.
- **Counting (`generated(name)`):** when `RuntimeOptions.countGenerated` is enabled, the runtime counts every id issued
  through `generator`, `stringGenerator`, `text(name)`, `get` by an interface type, `filler()`, and `UuidV7Generator`
  (even by concrete type). Concrete `TimeBasedGenerator`, `SegmentGenerator`, and `PeriodicSegmentGenerator` views
  fetched via `get` or `periodic(name)` are not counted.

## Specs

Each spec is built with `builder(<required>)`; remaining fields carry defaults. `RuntimeSpec.toBuilder()` derives a
modified copy (including `removeGenerator(name)`).

| Spec | Required | Optional (default) |
|---|---|---|
| `StoreSpec`: a store; `type` picks the `StoreProvider` | `type` | `timeout` (`2s`), `option(k, v)`, `options(map)` |
| `MachineSpec.Leased`: a slot leased from a store | `store` | `bits` (`10`), `ttl` (`30s`), `tolerance` (`1s`), `acquireTimeout` (the `ttl`), `slotOffset` (`0`), `preferredSlot`, `ownerKey`, `namespace` (runtime's) |
| `MachineSpec.Static`: a slot kept unique by deployment | `slot` | `bits` (`10`), `stateFile`, `ahead` (`10s`), `notBefore`, `namespace` |
| `GeneratorSpec.Snowflake`: time-based `long` generator | | `layout` (`SNOWFLAKE_MS`), `regression`, `codec`, `machine` (`default`) |
| `GeneratorSpec.CosId80`: 80-bit CosId, text via `PartsCodecSpec` | | `layout` (`COSID_80`), `regression`, `codec` (radix 62), `machine` (`default`) |
| `GeneratorSpec.Segment`: segment generator | `store` | `batch`, `codec` |
| `GeneratorSpec.PeriodicSegment`: periodic segment | `store`, `period`, `zone` | `batch`, `periodic`, `codec` (`"-"` prefix) |
| `GeneratorSpec.Custom`: user `long` generator by name | `reference` | `codec` |
| `GeneratorSpec.Instance`: user `long` generator instance | `ids` | `codec` |
| `GeneratorSpec.UuidV7`: RFC 9562 UUIDv7 (D46); no machine, store nor codec | | |
| `GeneratorSpec.Disabled(spec)`: declared but not created; calls throw `GeneratorDisabledException` (D24) | `generator` | |

`Custom` and `Instance` replace 4.x `IdGeneratorProvider.set(name, generator)`. `RuntimeOptions.generators` resolves a
`Custom` reference (in Spring, a bean name; a missing bean fails startup). The runtime does not own user generators—it
neither closes nor renews them—yet serves them through `generator`, `text`, `IdFiller`, `describe()` (strategy
`custom`), `countGenerated`, and `Disabled`. Layout-dependent codecs (`CodecSpec.Friendly`, or `CodecSpec.DatePrefix`
with `source = ID_TIME`) are rejected on `Custom` and `Instance`.

Machines: `machine(spec)` sets the default machine (`RuntimeSpec.DEFAULT_MACHINE = "default"`); `machine(name, spec)`
declares a [named machine](slot-lease.md#named-machines), which time-based generators choose via `machine(name)`. Only
machines chosen by at least one enabled generator start.

The generator named **`default`** (`RuntimeSpec.DEFAULT_GENERATOR`) replaces 4.x *share*: it is the primary Spring bean
and the unnamed generator used by `cosid-server`'s `/ids` endpoint.

## Start and close

1. **Validate everything at once (`RuntimePlan`):** every problem is collected and reported together, one per line.
   Checks include portable key/namespace rules (`StoreKeys`: namespaces `1..100` chars of `A-Za-z0-9._:-`, names
   without `/`, whitespace, or ZooKeeper-illegal characters, keys `<= 255` chars), unknown stores or unknown
   `StoreProvider` option keys, `slotOffset + 2^bits <= 2^nodeBits`, `store.timeout <= batch.reserveTimeout`, missing
   machines, duplicate machine namespaces or duplicate static `stateFile` paths, future epochs, and `cosid80` with
   `friendly` in a DST-fallback zone. `Disabled` generators are skipped and do not open stores or start machines.
2. **Open stores:** only stores referenced by enabled generators or started machines are opened.
3. **Start machines:** default machine first, then named machines in name order.
4. **Create generators.**

If any step fails, everything opened earlier is rolled back and closed. `close()` runs in exact reverse: generators
move to terminal state (each time-based generator returning its exact last timestamp), each machine releases its lease
with the maximum `lastIssued` of its own generators, stores close, and any runtime-created executor closes.

The generator set is fixed at startup (D17). To add, remove, or adjust generators programmatically, transform the
`RuntimeSpec` before `start` (in Spring, declare a `static @Bean` `RuntimeSpecCustomizer`).

## Stores

```java
public interface StoreProvider {
    String type();                                       // "jdbc", "redis", "mongo", "zookeeper", "remote" or custom
    default Set<String> options() { return Set.of(); }   // accepted option keys; unknown keys fail startup
    Store open(StoreConfig config);
}

public interface Store extends AutoCloseable {
    RangeStore ranges();
    SlotLeaseStore slots();
}

public final class StoreConfig {                         // built with StoreConfig.builder(name, type)
    String name();
    String type();
    Duration timeout();                                  // default 2s
    Map<String, Object> options();
    Optional<Object> client();
}
```

Providers are discovered via `ServiceLoader`. `RuntimeOptions.storeProviders` (in Spring, `StoreProvider` beans) add
providers and take precedence for the same `type`. Configured option keys are matched against `StoreProvider.options()`
using relaxed matching (ignoring case, `-`, and `_`, so `init-schema` and `initSchema` match); unknown keys fail
startup. `client` passes an existing connection object (`DataSource`, Lettuce client/connection, `MongoClient`,
`CuratorFramework`); without one, the provider creates its own connection from `options` and closes it with the store.
Each store enforces `timeout` natively (JDBC query timeout, Redis command timeout, Mongo `timeoutMS`, Curator, HTTP).

A custom backend implements `RangeStore` and `SlotLeaseStore` and verifies against the
[Store TCK](../backends/test-suite.md).

## RuntimeOptions

| Option | Default |
|---|---|
| `time` | `TimeSource.SYSTEM` |
| `executor` | empty: the runtime creates a virtual-thread executor and closes it |
| `listener` | `GeneratorListener.NOOP`: drives [metrics](../operations/monitoring.md) |
| `storeProviders` | none beyond `ServiceLoader` |
| `clients` | existing client objects keyed by store name |
| `hostResolver`, `port` | derives the owner key: `host:port`, or `host:pid` without a port |
| `codecs` | resolves `CodecSpec.Custom`; by class name by default |
| `generators` | resolves `GeneratorSpec.Custom`; always empty by default |
| `countGenerated` | `false`: counts ids issued through runtime views (`generated(name)`), at a small per-id cost |

## Module exports and Java type compatibility

`cosid-core` declares JPMS module `me.ahoo.cosid.core` (D12): it requires only `org.slf4j`, uses
`me.ahoo.cosid.store.StoreProvider`, and exports strictly the 9 public API packages (`me.ahoo.cosid`, `.accessor`,
`.codec`, `.lease`, `.observe`, `.runtime`, `.segment`, `.store`, `.time`). Everything under `me.ahoo.cosid.internal`
stays unexported.

Public types evolve only by backward-compatible addition (D39, D40):

- **Specs, options and SPI values are final classes with builders:** `RuntimeSpec`, `StoreSpec`, `MachineSpec.*`,
  `GeneratorSpec.*` (except `Disabled`), `BatchPolicy`, `PeriodicPolicy`, `RuntimeOptions`, `StoreConfig`, `SlotLease`,
  `AcquireResult.Acquired`, and `GeneratorInfo`. Construct them via `builder(...)` and derive variants via `toBuilder()`
  or `with*`. They have no public constructors; minor releases only add optional builder fields with defaults matching
  prior behavior.
- **Closed values stay records:** `Range`, `IdParts`, `GroupedId`, `Owner`, `Layout`, `ClockRegressionPolicy`,
  `StringIdGenerator`, codec specs (`CodecSpec.*`, `PartsCodecSpec.*`, `GroupedCodecSpec.*`),
  `AcquireResult.Exhausted`, and `GeneratorSpec.Disabled`. Their canonical constructors and record patterns are part of
  the API promise.
- **Sealed spec interfaces may gain variants in minor versions:** `GeneratorSpec`, `MachineSpec`, `CodecSpec`,
  `PartsCodecSpec`, and `GroupedCodecSpec`. Keep a `default` branch in `switch` expressions over them. `AcquireResult`
  is closed.
- **Not covered:** `me.ahoo.cosid.internal.*` and the Spring binding record `CosIdProperties` (the `cosid.*` property
  keys and defaults are stable, not the binding class).

## Owner key

The owner key of a leased slot resolves in order: `machine.leased.owner-key` if set; `host:port` when a port is known
(the web server port in Spring); otherwise `host:pid`. Spring Cloud's `InetUtils` supplies the host when present. The
owner key drives only sticky slot selection and observability—uniqueness never depends on it.

## describe()

`describe()` replaces 4.x's 15 `*Stat` classes: it returns a `Map<String, GeneratorInfo>` in name order carrying each
generator's `strategy`, `store`, and strategy-specific `details` (flat layout fields `epoch`/`unit`/`timeBits`/`nodeBits`/`seqBits`
plus `lastIssuedMillis`, `slot`, `node`, `floor`, `ceiling`, `slotValid`, `machine`, `machineNamespace` for time-based
generators; `key`, `step`, `maxBatch`, `lookahead`, `reserveTimeout`, `batch`, `held` for segments, plus `zone`,
`prewarm`, `sealAfter`, `period` for periodic segments; `version`, `text` for `uuidv7`; `class` for `custom`; or
`disabled` alone when disabled). Issued counts are exposed separately via `generated(name)` rather than in `details`.
The Spring Actuator `cosid` endpoint serves `describe()` directly.
