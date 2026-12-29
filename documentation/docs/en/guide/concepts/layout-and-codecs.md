# Layouts and Codecs

CosId separates **id generation** from **text encoding** by construction. A generator produces a raw `long`, `IdParts`,
or `GroupedId` without knowing how it will be formatted; a **codec** turns that value into text and decodes it back.
Because generation and encoding are decoupled, wrapping, counting, or inspecting a generator can never silently change
its text form.

```mermaid
flowchart LR
    G["Generator: long / IdParts / GroupedId"] --> B["Base Codec: radix / friendly / custom"]
    B --> D1["Decorations: date-prefix / prefix / suffix"]
    D1 --> T["Text ID (reversible via decode)"]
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

## Layout: the single source of bit truth

`Layout` is the one place for all bit arithmetic of Snowflake-style ids: `time | node | seq` from the high bits down.
Packing, unpacking, JS-safety checks and `Friendly` formatting all read the same `Layout`, so widths and masks can
never disagree.

<p align="center"><img src="/assets/design/Snowflake-identifier.png" alt="Snowflake layout"/></p>

```java
public record Layout(Instant epoch, ChronoUnit unit, int timeBits, int nodeBits, int seqBits, long seqResetThreshold) {
    public static final int LONG_BITS = 63;
    public static final int JS_SAFE_BITS = 53;
    public static final Instant COSID_EPOCH = Instant.ofEpochMilli(1577203200000L);

    public static long defaultSeqResetThreshold(int seqBits);   // 2^(seqBits - 1) - 1
    public long pack(long time, int node, long seq);            // layouts of at most 63 bits
    public IdParts unpack(long id);                             // layouts of at most 63 bits
    public int totalBits();
    public boolean isJsSafe();                                  // totalBits <= 53
    public static boolean isJsSafe(long id);
    public Layout withNodeBits(int nodeBits);
}

public record IdParts(long time, int node, long seq) {
    public Instant instant(Layout layout);
}
```

| Preset | Epoch | Unit | time / node / seq | Total | Notes |
|---|---|---|---|---|---|
| `SNOWFLAKE_MS` (default) | 2019-12-24T16:00:00Z (`1577203200000`) | ms | 41 / 10 / 12 | 63 | 4.x default (D16): ids stay numerically continuous after migration |
| `SNOWFLAKE_S` | the same | s | 31 / 10 / 22 | 63 | |
| `JS_SAFE_MS` | the same | ms | 41 / 3 / 9 | 53 | fits a JavaScript `number`; at most 8 slots |
| `JS_SAFE_S` | the same | s | 31 / 3 / 19 | 53 | |
| `COSID_80` | Unix epoch (`Instant.EPOCH`) | ms | 44 / 20 / 16 | 80 | 80-bit CosId: text/parts only, through a `PartsCodec` |

- A layout is validated at construction: `timeBits` in `1..63`, `nodeBits` in `0..31`, `seqBits` in `1..62`,
  `seqResetThreshold` in `[0, 2^seqBits - 1]`, `unit` either `MILLIS` or `SECONDS` (a seconds epoch must be whole
  seconds). Calling `pack` or `unpack` on a layout wider than 63 bits throws `IllegalStateException`.
- **The node bits must cover the machine slots.** A time-based generator issues with the slot of its machine (the
  default one, or a [named machine](slot-lease.md#named-machines)), and its node is `slot-offset + slot`; start-up
  fails unless `slot-offset + 2^bits <= 2^nodeBits` for every time-based generator. `JS_SAFE_*` (3 node bits) therefore
  needs `machine.leased.bits: 3` or less.
- `seqResetThreshold` preserves 4.x low-bit scattering: each new time unit continues from `lastSeq + 1` until
  `lastSeq >= seqResetThreshold` (half the sequence range by default), then resets to `0`, so lightly loaded ids modulo
  a small divisor spread evenly.
- In Spring, `layout` selects a preset and `epoch`, `unit`, `time-bits`, `node-bits`, `seq-bits`,
  `seq-reset-threshold` override its fields. A `cosid80` generator takes `COSID_80` only and allows overriding bit widths
  and `seq-reset-threshold`, while keeping the Unix epoch and milliseconds with `timeBits + seqBits <= 63` (D36).

### TimeBasedGenerator

One class issues every leased or static time-based id, for any layout; 4.x required a class per unit and encoding plus
decorator chains.

```java
public final class TimeBasedGenerator implements IdGenerator, PartsIdGenerator, AutoCloseable {
    public String name();
    public long generate();            // layouts of at most 63 bits
    public IdParts nextParts();        // any layout, COSID_80 included
    public Layout layout();
    public int slot();                 // slot of the current binding
    public int node();                 // slot + nodeOffset (the node encoded into ids)
    public long lastIssuedMillis();    // exact once close() has returned
    public void close();
}
```

Issuing an id executes a short critical section inside `TimeSequencer`: read the current `SlotBinding` and time, verify
the timestamp falls in `(floor, ceiling]`, advance the sequence and publish with release semantics. **Every wait and
every listener callback happens outside the lock** (waiting past `floor`, sequence exhaustion, clock regression, or
waiting at `ceiling` for renewal), which keeps 5.0 on par with 4.x at 16 threads without lock convoying (D25).

### Clock regression

`ClockRegressionPolicy(borrowUpTo, waitUpTo)`, default `5ms` / `1s`:

| The clock went back by | Generator action |
|---|---|
| at most `borrowUpTo` | keeps issuing on the last time unit ("borrows" from the future) |
| at most `waitUpTo` | releases the lock and waits for the clock to catch up |
| more | throws `ClockBackwardsException` |

`ClockRegressionPolicy.FAIL` (`0ms` / `0ms`) fails immediately. `waitUpTo` also bounds how long a generator waits for a
lease renewal when its timestamp reaches the slot window `ceiling` before throwing `SlotWindowExceededException`. None
of this affects cross-instance uniqueness: that is enforced strictly by the [slot lease](slot-lease.md) window.

## Coordination-free time-based ids: UUIDv7

When you want time-ordered standard UUIDs without any store, machine slot, or lease, CosId provides `UuidV7Generator`
(D46, RFC 9562 §5.7 and §6.2 Method 1):

```java
public final class UuidV7Generator implements Supplier<String> {
    public String name();
    public UUID generateUuid();        // version 7, variant 2; strictly increasing per instance
    public String generate();          // canonical 36-character lowercase text
    public String get();               // delegates to generate()
}
```

- **Bit layout (128 bits):** 48-bit Unix millisecond timestamp + 4-bit version (`7`) + 16-bit monotonic counter
  (`rand_a` 12 bits + top 4 bits of `rand_b`) + 2-bit variant (`0b10`) + 58 random bits.
- **Lock-free monotonic hot path:** `(millis << 16) | counter` is packed in a single `AtomicLong`. Each new
  millisecond initializes the counter to a random value below `2^15`, guaranteeing at least **32,768 ids per
  millisecond** per instance before the counter carries into the next millisecond. On a clock regression, the generator
  keeps counting forward on the last timestamp until the clock catches up. Passing 48 timestamp bits (year 10889)
  throws `TimeOverflowException`.
- **Probabilistic uniqueness without coordination:** across instances, uniqueness relies on the random counter start
  and 58 random bits—no store or slot lease is needed. Because those random bits come from `ThreadLocalRandom`, UUIDv7
  ids are **unique, not cryptographically unpredictable**: never use them as secrets or bearer tokens.

## Codecs

| Codec | Text | Notes |
|---|---|---|
| `Radix.of(radix, width, padStart)` | base 2–62 (`0-9A-Za-z`) | one class for base 10, 36 and 62; `decode` checks overflow. `Radix.of(62, 11, true)` matches 4.x `Radix62IdConverter.PAD_START` |
| `Friendly.of(layout, zone, padStart)` | `yyyyMMddHHmmssSSS-node-seq` | time-based `long` ids; zone is always explicit; `padStart` pads node and sequence to their layout widths |
| `withPrefix`, `withSuffix` | `O` + text | default methods on `IdCodec`; `decode` verifies and strips the affix |
| `DatePrefix.of(pattern, delimiter, source)` | `20261027-` + text | describes a prefix; `apply(inner, zone, time, layout)` wraps an `IdCodec`. `source = ID_TIME` (time-based only) or `NOW` (injected `TimeSource`) |
| `PartsCodec.radix(layout, radix)`, `PartsCodec.friendly(layout, zone[, padStart])` | 80-bit CosId text | each part has fixed width (and `padStart` defaults to `true` for `friendly`), so text sorts like the id |
| `GroupedCodec.datePrefix(...)`, `GroupedCodec.valueOnly(valueCodec)` | `20261027-000042` | periodic segments: period prefix, custom `pattern` (D51), business prefix before period, or value-only |
| custom `IdCodec` | | resolved by class name or Spring bean name (`custom`) |

In configuration a codec is an **ordered list**, applied in the order written. The first item turns the id into text
(`radix`, `friendly` or `custom`); without one the text is decimal. Following items (`prefix`, `suffix`, `date-prefix`)
wrap that text:

```yaml
cosid:
  generators:
    order:
      strategy: segment
      store: db
      codec:
        - radix: { radix: 62 }                                          # 1. base 62
        - date-prefix: { pattern: yyMMdd, delimiter: "", source: NOW }  # 2. 261027qZ
        - prefix: "O"                                                   # 3. O261027qZ
    trace:
      strategy: snowflake
      codec:
        - friendly: { zone: "+08:00" }                                  # 20261027153012123-0003-0017
    token:
      strategy: cosid80
      codec:
        - radix: { radix: 62 }                                          # one radix (62 or 36) or friendly item
```

Every standard codec is reversible: `codec.decode(text)` recovers the id (except `GroupedCodec.valueOnly` or a custom
unbounded period without a delimiter), and `layout.unpack(id)` recovers its `IdParts`, replacing 4.x
`SnowflakeIdStateParser`.

### Friendly text and daylight saving time

Friendly text formats local wall time **without a UTC offset**, matching 4.x. When a time zone sets its clocks back
(as at the end of daylight saving time), one hour of local time (30 minutes on Lord Howe Island) repeats, so **two
different ids of one node can produce identical text**: in `America/New_York`, ids issued at `05:14:35.606Z` and
`06:14:35.606Z` on 1 November 2026 both format as `20261101011435606-…`. `decode` resolves ambiguous text to the
earlier instant, so ids from the second pass decode to a different id.

At startup, `RuntimePlan` scans the zone's `ZoneRules` from 24 hours before now for any active or future overlap
transition:

| Where | Behavior in a zone that will set its clocks back |
|---|---|
| `cosid80` with `friendly` | the text *is* the id, so the runtime **refuses to start** (`CosIdException`); the error names the next fallback transition and the fixed offset for hosts in that zone |
| `snowflake` with `friendly` | starts (the numeric `long` id remains unique) and logs a `WARN`. The text itself is **not** unique, so never use it as a key in text-only sinks (`@CosId` `String` fields, Activiti, Flowable, Axon, or `cosid-server` `/strings`) |
| `Friendly.of`, `PartsCodec.friendly`, `@AsString(codec = Codec.FRIENDLY)`, `CodecSpec.Custom` / `Instance` | unchecked by the runtime: you are responsible for choosing a safe zone |

If you omit `zone`, Spring uses the host's system zone. UTC, fixed offsets (`"+08:00"`, `"+02:00"`), and zones that no
longer observe DST (`Asia/Shanghai`) have no future overlap transitions and start cleanly. Even then, prefer a fixed
offset for `cosid80`: named zone rules depend on JDK `tzdata` updates, which can change later
([details](../../reference/config/generators.md#the-zone-of-friendly)).

This check runs per runtime. **Runtimes that share a machine namespace must configure the same `zone`** for `cosid80`
with `friendly` and for any `snowflake` whose friendly text is stored as the key: if a slot moves from an instance in
`Asia/Shanghai` to one in `UTC`, local time jumps back by eight hours and can collide with previously issued texts.
Nothing enforces this across instances—always set `zone` explicitly instead of relying on host defaults.

To migrate off a DST zone safely, switch to a **fixed offset** equal to the **largest offset the zone uses during the
year** (its summer DST offset): `"+02:00"` for `Europe/Berlin`, `"-04:00"` for `America/New_York`, `"+11:00"` for
`Australia/Sydney`. Local time in the text then never moves backward. A smaller offset (including UTC for zones east of
UTC, such as `Europe/Berlin`) moves local time backward and can collide with recent ids. If hosts previously issued ids
in multiple zones, pick the easternmost (largest) offset among them (`"-04:00"` rather than `"-07:00"`), and stop all
old-zone instances before starting new-offset instances so an old-zone instance cannot reclaim a slot and roll local
time back. In a greenfield system with no prior text ids, `UTC` is safe.

Texts written before the switch must still be decoded with the old zone: decoding winter texts with the summer fixed
offset shifts them an hour early, producing a different `snowflake` id
([migration details](../../reference/config/generators.md#the-zone-of-friendly)).

## Small helpers

`IdGenerators` provides small combinators replacing the 4.x utility classes:

| 4.x | 5.0 |
|---|---|
| `IntegerIdGenerator` | `IdGenerators.toInt(ids)`: an `IntIdGenerator`, throwing `IdOverflowException` past `Integer.MAX_VALUE` |
| `UncertaintyIdGenerator` | `IdGenerators.uncertain(ids, bits, random)`: appends `bits` (`1..62`) random low bits, throwing `IdOverflowException` on overflow |
| `AtomicLongGenerator`, `UuidGenerator` | `IdGenerators.local()`, `IdGenerators.uuid()` (random v4 text); for time-ordered UUIDs, use the [`uuidv7`](../../reference/config/generators.md#uuidv7) strategy |
| `LazyIdGenerator` | `IdGenerators.lazy(() -> runtime.generator("order"))` |
| `SafeJavaScriptSnowflakeId` | `Layout.JS_SAFE_MS` / `Layout.JS_SAFE_S` |
