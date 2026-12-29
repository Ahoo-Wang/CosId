# Segments and Periodic Segments

A segment generator achieves uniqueness through **atomic range reservation**: the store hands out disjoint intervals
`[start, end)` in one atomic step, and the generator issues every value inside its interval locally using a single
lock-free `AtomicLong` increment. Ids are dense and strictly increasing within one instance, the hot path takes no lock
and allocates nothing, and the store is touched only once per range.

## First principle: the RangeStore contract (S1–S6)

```java
public record Range(long start, long end) {}

public interface RangeStore extends AutoCloseable {
    /** Atomically reserves [start, start + size); a new key starts at initialOffset. */
    Range reserve(String key, long size, long initialOffset);
    /** Optional: seals the key; every later reserve fails while the value is kept. */
    default boolean seal(String key) { return false; }
}
```

Every store backend passes the same TCK invariants:

| # | Invariant |
|---|---|
| S1 | ranges of one key are pairwise disjoint and grow strictly in completion order |
| S2 | a new key's first range starts at `initialOffset`; of concurrent first reservations, only one creates it |
| S3 | the returned `Range` is authoritative: the client never infers a boundary (4.x inferred `maxId - step`) |
| S4 | gaps are allowed (timeouts, crashes, discarded ranges), duplicates never (D19) |
| S5 | values stay in `[0, Long.MAX_VALUE)`: past it throws `RangeExhaustedException`, never wrapping around |
| S6 | a sealed key is never recreated; runtime code never physically deletes a key |

Range keys are `{namespace}/{generator}`, and `{namespace}/{generator}/{period}` for periodic segments.

## Adaptive buffering and lock-free hot path

```mermaid
flowchart LR
    C["Caller: generate()"] --> H["Hot Path: read volatile current, AtomicLong increment"]
    H -->|"value < end"| OK["Return ID (no lock, no allocation, no I/O)"]
    H -->|"exhausted / expired"| S["Slow Path: tryLock + brief spin, switchLock"]
    S --> Q["Poll ready queue & record usage in BatchSizer"]
    S -->|"readyValues < batch"| R["Single-flight RangeStore.reserve on virtual-thread executor (off-lock)"]
    R --> Q
```

```java
public final class BatchPolicy {                     // built with BatchPolicy.builder(); BatchPolicy.DEFAULT for defaults
    public static final long DEFAULT_STEP = 100;
    public static final long DEFAULT_INITIAL_OFFSET = 1;
    public static final long DEFAULT_MAX_BATCH_VALUES = 1L << 20;  // 1,048,576
    public static final Duration MIN_RANGE_TTL = Duration.ofMillis(1);

    long step();                                     // default 100: smallest reservation
    long initialOffset();                            // default 1, matching 4.x (0 means unset in @CosId)
    Duration lookahead();                            // default 1s: time budget for held ids; ZERO disables prefetch
    long maxBatch();                                 // default max(step * 1000, 2^20) rounded up to step
    Duration reserveTimeout();                       // default 3s: how long a caller waits for a refill
    Optional<Duration> rangeTtl();                   // default empty: drop ranges unused this long
    public static Builder builder();
    public static long defaultMaxBatch(long step);
    public BatchPolicy withStep(long step);
    public BatchPolicy withLookahead(Duration lookahead);
}
```

### Time-budgeted sizing and short-burst protection

A reservation size is `min(maxBatch, roundUpToStep(rate * lookahead))`, always at least `step`. Busy generators
reserve larger ranges while quiet ones stay small, so restarts never burn large blocks. This single `lookahead` time
budget replaces 4.x's `safeDistance`, `maxPrefetchDistance`, and prefetch period.

To prevent **short bursts from over-reserving**, `BatchSizer` measures consumption rate over observation windows of at
least `lookahead`:

- **Incomplete window (`elapsed < lookahead`):** values consumed so far are divided by the **full `lookahead`**, never
  by a tiny sub-millisecond burst duration. A sudden burst of 100 ids in 1 ms is counted as 100 ids within the
  `lookahead` budget rather than extrapolated into 100,000 ids/s.
- **Completed window (`elapsed >= lookahead`):** the window's rate commits into `committedRate` with exponential decay
  (`decay = 0.5^(elapsed / lookahead)`), so idle periods naturally shrink the batch size back toward `step`.

### Hot path, single-flight refills, and failure handling

- **Lock-free hot path:** `generate()` reads one `volatile RangeCursor` and performs one atomic increment. Only
  switching ranges acquires `switchLock` (with a brief spin first, since switching takes microseconds), and
  `switchLock` **never covers I/O**.
- **Single-flight refills and caller takeover:** at most one `RangeStore.reserve` runs in flight on `refillExecutor`
  (virtual threads by default). If `ready` is empty and the executor has not yet claimed the pending refill, a waiting
  caller executes `reserve` directly (still off-lock) and takes `range.start()` immediately—avoiding thread hand-off
  overhead when prefetching is off (`lookahead: 0`, `step: 1` matches 4.x `DefaultSegmentId`). Because a caller running
  `reserve` directly is bounded only by the store timeout, startup enforces `store.timeout <= reserveTimeout`.
- **Timeout without cancellation:** a caller that waits longer than `reserveTimeout` receives
  `RangeUnavailableException`, while the in-flight reservation is **not** cancelled and still queues its range upon
  arrival (avoiding wasted ranges and counting one `reserve-wait` store timeout event per refill).
- **Exponential backoff on failure:** after a failed refill, callers with no remaining values fail fast with
  `RangeUnavailableException` until a retry deadline (`100ms`, doubling up to `5s`), preventing retry storms and
  reporting `onRefillFailed`.
- **Client-side high-water guard:** `SegmentGenerator` checks every returned range against its highest previously seen
  value (`highWater`) and rejects overlapping ranges as refill failures, reinforcing S1 even against a misbehaving
  store.
- **`range-ttl` for cross-instance trend ordering:** when set (minimum `1ms`), held ranges expire after `range-ttl`
  using `ExpiringRangeCursor` so ids across instances stay trend increasing. When unset, the hot path performs no clock
  checks at all.
- **Inspection:** `SegmentGenerator` exposes `name()`, `key()`, `policy()`, `held()` (usable remaining values), and
  `batch()` (next reservation size), which feed `CosIdRuntime.describe()` and Micrometer gauges.

## Periodic segments

A periodic segment restarts its sequence each year, month or day for business numbers such as `20261027-000042`
(replacing 4.x grouped segments):

```java
public final class PeriodicSegmentGenerator implements GroupedIdGenerator, AutoCloseable {
    public String name();
    public GroupedId generate();          // GroupedId(period, value): ("20261027", 42)
    public String currentPeriod();
    public long held();
    public long batch();
    public void close();
}

public final class PeriodicPolicy {       // built with PeriodicPolicy.builder(); PeriodicPolicy.DEFAULT for defaults
    Duration prewarm();                   // default 1m: create and warm up the next period this long before rollover
    Optional<Duration> sealAfter();       // default empty: seal past period keys this long after the period ends
    public static Builder builder();
}
```

- `Period.YEAR`, `YEAR_MONTH` and `YEAR_MONTH_DAY` produce store period keys `2026`, `202610` and `20261027`; the
  **time zone is explicit** (4.x used the server's default zone).
- At most two `SegmentGenerator` instances are held at once: the current period and, starting `prewarm` before the
  period ends, the prewarmed next period. Crossing midnight therefore performs no synchronous store I/O on the hot
  path, eliminating 4.x's rollover stall.
- `seal-after` asynchronously seals a past period's store key that long after the period ended (use a day or more). Any
  instance with a lagging clock still requesting the old period receives `RangeSealedException`: failing rather than
  risking duplicates (S6).
- Runtime code never deletes keys (D23). Old periods are cleaned offline with
  `cosid-migration purge --before <period>`.
- Text formatting is configured via the codec list:
  - A leading `date-prefix` item places the period first, followed by value codecs.
  - A `period` item places the period anywhere in the chain (for example, after a business prefix, matching 4.x
    `before-prefix: true`), or disables it (`enabled: false`, which omits the period and makes `decode` unsupported).
  - Setting `period.pattern` (such as `yyMMdd`, D51) changes only the formatted text while store keys and
    `GroupedId.period()` keep the preset format (`yyyyMMdd`). See [Periodic segment codecs](../../reference/config/generators.md).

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

Generate formatted text with `runtime.text("bill").get()` (the unified text API), format a `GroupedId` explicitly with
`runtime.get("bill", GroupedCodec.class).encode(id)`, or let `@CosId` fill a `String` field.
