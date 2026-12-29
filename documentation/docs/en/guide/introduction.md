# Why CosId

CosId is a distributed ID generator for the JVM: it issues ids that are unique across every instance of a service (and
[across services](concepts/slot-lease.md#ids-unique-across-services) that share a namespace for them), fast enough that
id generation never shows up in a profile, and in the shape the application wants (a `long`, a short base-62 string, a
readable time-based text, a per-day bill number, or a time-ordered UUIDv7).

This site describes **CosId 5**. 5.0 is a clean-room rewrite with no backward compatibility; the offline
[migration tool](migration/from-4x.md) moves a 4.x deployment over.

| Line | Branch | Java / Spring Boot | Documentation |
|---|---|---|---|
| 5.x | `main` (the default branch) | 21+ / 4.2.1+ (5.0.0–5.1.1: 4.1.2+) | this site |
| 4.x | `4.x` (maintenance: bug fixes only) | 17+ / 4.x | the site of the 4.x release tags |

## First principles: three ways to be unique

A distributed ID generator has one non-negotiable property: **global uniqueness**. Order, throughput, tail latency,
availability and readability are secondary properties that can be traded deliberately. Every distributed id achieves
uniqueness through one of three mechanisms, and CosId implements all three:

| Source | Mechanism | Safety invariant / coordination | CosId strategies |
|---|---|---|---|
| **Space partitioning** | pack `(time, slot, sequence)` into disjoint bit fields | exclusive lease of a **time window** `(floor, ceiling]` on a slot, with `next floor >= previous ceiling` enforced atomically in the store (Window Invariant W) | `snowflake`, `cosid80` |
| **Range reservation** | atomically reserve `[start, end)` from a counter, then issue locally with a lock-free atomic increment | one atomic increment per range; returned ranges for a key are pairwise disjoint and strictly increasing (S1–S6) | `segment`, `periodic-segment` |
| **Randomness** | 48-bit Unix ms timestamp, version 7, 16-bit monotonic counter (random start `< 2^15`), variant `0b10` and 58 random bits (RFC 9562) | none: unique with overwhelming probability across instances, strictly increasing within one instance | `uuidv7` |

## Three-layer architecture

Because all uniqueness reduces to two store primitives (or none for `uuidv7`), CosId 5 separates the system into three
clean layers:

```mermaid
flowchart TB
    A["Assembly Layer: Spring Boot / cosid-server / Plain Java (RuntimeSpec -> CosIdRuntime)"]
    B["Local Algorithms (cosid-core): Layout, TimeSequencer, Codecs, SegmentGenerator, LeaseKeeper, UuidV7Generator"]
    C1["RangeStore.reserve / seal"]
    C2["SlotLeaseStore.acquire / renew / release"]
    A --> B
    B --> C1
    B --> C2
```

- **Assembly layer**: Spring Boot, `cosid-server`, `cosid-migration` and plain Java are thin shells over the same
  `RuntimeSpec` → `CosIdRuntime` factory.
- **Local algorithms (`cosid-core`)**: bit layout, sequencing, encoding, adaptive range buffering, periodic rollover
  and lease renewal live once in pure Java with `slf4j-api` as the only dependency.
- **Coordination primitives**: every backend (`jdbc`, `redis`, `mongo`, `zookeeper`, `remote`) implements only
  `RangeStore` and `SlotLeaseStore`, verified by the same [Store TCK](backends/test-suite.md).

## Choosing a strategy

| You want | Use |
|---|---|
| sortable 63-bit ids with no store round trip per id | `snowflake` on a leased (or static) machine slot |
| ids a JavaScript client can hold as a `number` | `snowflake` with `layout: JS_SAFE_MS` (53 bits) |
| short, dense, strictly increasing ids per key | `segment` |
| numbers that restart every year, month or day (`20261027-000042`) | `periodic-segment` |
| more than 64 bits, as text | `cosid80` (44-bit ms, 20-bit node, 16-bit sequence) |
| standard UUIDs, ordered by time, with no machine, store nor lease | `uuidv7` |
| ids from a generator of your own, served like the others | `custom` |
| ids for a client that is not on the JVM, or cannot reach a store | [cosid-server](server.md)'s optional `/ids` endpoints |

The [recipes](recipes.md) give the configuration for each.

## What CosId 5 guarantees

- **Uniqueness depends on no clock.** A machine slot is leased as a time window `(floor, ceiling]`; the store enforces
  `next floor >= previous ceiling`, and a generator never issues a timestamp outside its window. Clocks only decide
  *when* a lease expires, which affects availability, never safety. See [Machine Slot Lease](concepts/slot-lease.md).
- **Gaps are allowed, duplicates never.** Every failure path (a timeout, a crash, a discarded range) can only lose ids.
- **No global state.** Time source, executor, listeners and stores are injected; a single JVM may run several
  independent runtimes, each with its own incarnation.
- **Performance and features not below 4.x** (D21): every 4.x capability has a 5.0 counterpart, and each benchmark
  scenario is gated against 4.1.1 ([benchmarks](../reference/performance/benchmark.md)).

## Core metrics of an id scheme

- **Uniqueness** within a business key is the one property that cannot be traded.
- **Order**: B+ tree indexes append cheaply when ids increase; purely random ids split pages. Snowflake and UUIDv7 ids
  are trend increasing across instances by time; a segment is strictly increasing within one instance.
- **Throughput and stability**: ids are generated on every write, so both throughput and tail latency (p99, p99.9)
  matter. CosId keeps locks off the segment hot path, keeps all waits off the Snowflake lock, and keeps I/O off both.
- **Autonomy and availability**: a segment needs its store to refill (time-budgeted prefetching hides store latency), a
  Snowflake needs its slot lease renewed (one write every `ttl/3`) and a healthy clock, and UUIDv7 needs no store at all.

<p align="center">
  <img src="/assets/design/monotonically-increasing.png" alt="Monotonically increasing"/>
</p>

<p align="center">
  <img src="/assets/design/trend-increasing.png" alt="Trend increasing"/>
</p>

## Modules

| Artifact | Contents |
|---|---|
| `cosid-core` | JPMS module `me.ahoo.cosid.core`: generators, codecs, leases, `CosIdRuntime`, `@CosId` filling; exports only the 9 public API packages (`me.ahoo.cosid.internal` stays encapsulated); depends on `slf4j-api` only |
| `cosid-store-jdbc`, `-redis`, `-mongo`, `-zookeeper`, `-remote` | the five store backends implementing `RangeStore` and `SlotLeaseStore` |
| `cosid-spring-boot-starter` | Spring Boot integration (`cosid-core` + autoconfigure + `spring-boot-starter`); add the store artifact(s) you use |
| `cosid-jackson`, `cosid-mybatis`, `cosid-spring-data-jdbc`, `cosid-activiti`, `cosid-flowable`, `cosid-axon` | library integrations, one artifact per library (D29) |
| `cosid-sharding` | sharding algorithms (`ModCycle`, `IntervalTimeline`, `CachedSharding`) on `cosid-core` alone |
| `cosid-store-tck` | the store contracts, `InMemoryStore`, `ManualClock` and fault injection, for tests |
| `cosid-bom` | version alignment for every published artifact above |
| cosid-server (Docker image) | the remote store and optional `/ids` HTTP service; see [cosid-server](server.md) |
| `cosid-migration.jar` | the offline 4.x → 5.0 migration fat jar |
