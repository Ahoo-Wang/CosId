# Configuration Reference: Generators and Codecs

`cosid.generators.<name>`: one entry per generator, bound by `CosIdProperties.Generator`. Which properties apply
depends on the strategy. `default` is the primary `IdGenerator` bean (4.x's share). Names, like machine names, are
what every backend stores: no `/`, no whitespace, not `.` or `..`, and no control or private-use characters; a segment's
key `namespace/name[/period]` is at most 255 characters. Other names fail startup.

A name may contain a dot, such as `eshop-ordering.order` (one generator per aggregate). In Spring configuration it goes
in brackets, or the dot splits it: YAML `cosid.generators."[eshop-ordering.order]"`, properties
`cosid.generators[eshop-ordering.order].strategy=segment`. Without the brackets startup fails on the unknown keys, and
the message shows the bracketed form. Environment variables and system properties cannot write brackets (and are not
checked for unknown keys): a dotted name comes from a configuration file or the command line
(`--cosid.generators[eshop-ordering.order].strategy=segment`), not from `COSID_GENERATORS_...` variables.

## All strategies

| Property | Default | Meaning |
|---|---|---|
| `strategy` | | `snowflake`, `cosid80`, `segment`, `periodic-segment`, `custom` or `uuidv7` |
| `disabled` | `false` | declared but not created; its bean throws `GeneratorDisabledException` (D24) |
| `codec` | `[]` (decimal for `snowflake`, `segment`, `custom`; `radix: 62` for `cosid80`; `date-prefix` (`-`) for `periodic-segment`; rejected on `uuidv7`) | the codec list, applied in order (below) |

A key of another strategy, such as `period` on a `segment` or `store` on a `snowflake`, does not apply: it is ignored,
with a `WARN` in the log that names it. (`cosid80` and `uuidv7` refuse such keys.)

## `snowflake` and `cosid80`

| Property | Default | Meaning |
|---|---|---|
| `layout` | snowflake `SNOWFLAKE_MS`; cosid80 `COSID_80` | the preset: snowflake `SNOWFLAKE_MS`, `SNOWFLAKE_S`, `JS_SAFE_MS` or `JS_SAFE_S`; cosid80 `COSID_80` only |
| `epoch` | the preset's | snowflake: overrides the epoch (an `Instant`, `2019-12-24T16:00:00Z`; must not be in the future, whole seconds for `SECONDS`); an error on cosid80, which keeps the Unix epoch |
| `unit` | the preset's | snowflake: `MILLIS` or `SECONDS`; an error on cosid80, which keeps milliseconds |
| `time-bits`, `node-bits`, `seq-bits` | the preset's | override the widths (4.x `timestamp-bit`, `machine-bit`, `sequence-bit` for cosid80); `node-bits` holds the machine's `slot-offset + 2^bits` |
| `seq-reset-threshold` | the preset's; half the sequence range when `seq-bits` is set | the highest sequence a new time unit may start from (4.x `sequence-reset-threshold`); `0` to `2^seq-bits − 1` |
| `machine` | the `cosid.machine` | the named machine (`cosid.machines.<name>`) whose slot the ids carry |
| `regression.borrow-up-to` | `5ms` | the largest clock regression issued on the last time unit |
| `regression.wait-up-to` | `1s` | the largest regression waited out; beyond it, `ClockBackwardsException` |

`cosid80` starts from `Layout.COSID_80` (44-bit ms since the Unix epoch, 20-bit node, 16-bit sequence) and must stay
wider than 63 bits, with `time-bits + seq-bits` at most 63. Its codec is a single item: `radix` with `radix` 62 or 36
only (the layout gives each part its width, so `width` and `pad-start` are errors), or `friendly`, whose `pad-start`
applies (4.x `cosid.generator.pad-start`) and whose `zone` must not set its clocks back
([below](#the-zone-of-friendly)).

```yaml
cosid:
  generators:
    token:
      strategy: cosid80
      node-bits: 16              # 4.x cosid.generator.machine-bit
      seq-reset-threshold: 1023  # 4.x cosid.generator.sequence-reset-threshold
      codec: [ { friendly: { zone: "+08:00", pad-start: false } } ]
```

4.x `cosid.generator.namespace` (machine ids shared by several services) becomes a named machine:
`machine: <name>` on the generator and `cosid.machines.<name>.namespace` ([basic](basic.md), and
[ids unique across services](../../guide/concepts/slot-lease.md#ids-unique-across-services)).

## `custom`

A user `IdGenerator` bean (4.x `IdGeneratorProvider.set`); the runtime hands it out (its bean, `IdFiller`, the
endpoint) but does not close it.

| Property | Default | Meaning |
|---|---|---|
| `ref` | | required: the bean name, other than every generator's name; the bean must not depend on `CosIdRuntime` |

Its `codec` follows the rules of `segment` (no `friendly`, no `date-prefix` from the id time).

## `uuidv7`

UUIDv7 ids ([RFC 9562 §5.7](https://www.rfc-editor.org/rfc/rfc9562#section-5.7), D46): a 48-bit Unix millisecond
timestamp, version 7, a 16-bit counter (the 12 bits of `rand_a` and the top 4 bits of `rand_b`, as §6.2 method 1
allows), variant `10` and 58 random bits. Their text is the canonical 36-character form, such as
`019a2c5e-3f40-7123-8c4d-2f1e9a7b6c50`; other text codecs (radix and the like) may come in a later release.

```yaml
cosid:
  generators:
    order:
      strategy: uuidv7
```

It needs **no machine, store nor lease**: an application whose generators are all `uuidv7` starts without any
`cosid.machine.*` or `cosid.stores.*`. It has no properties of its own. `machine` fails startup, as do the keys of the
other strategies that have no default (`layout`, `epoch`, `time-bits`, `store`, `period`, `codec`, …); keys with a
default (`step`, `initial-offset`, `lookahead`, `reserve-timeout`, `prewarm`, `regression.*`) cannot be told from their
default and are ignored.

- **Unique without coordination**: the ids of one instance never collide (its counter separates them), and two ids of
  different instances collide only with the same millisecond, the same counter value and the same 58 random bits. Each
  instance starts its counter at a random value below 2¹⁵ in each millisecond, so for m instances that each issue k ids
  in one millisecond the expected collisions in that millisecond are about m²k² / 2⁷⁴. For example, 100 instances at
  1,000 ids per millisecond each (100 million ids per second in all) expect about one collision in 60 years.
- **Ordered within one generator instance**: each id is greater than the one before, as a `UUID` and as text. The
  counter counts on within the millisecond, from its random start below 2¹⁵, so one instance issues at least 2¹⁵
  (32,768) ids per millisecond, about 33 million per second, on the clock's timestamp. The timestamp runs ahead of the
  clock in two cases only: more ids than that, kept up (a full counter borrows the next millisecond), and a clock that
  goes back (the last timestamp is kept until the clock catches up). Ids of different instances or processes are ordered
  by their millisecond only.
- **Not a secret**: the random bits come from `ThreadLocalRandom` and the timestamp is in the clear. Never use an id as
  a token or to guard a resource.

The runtime hands out its text with `runtime.text("order")` (and `@CosId` `String` or `java.util.UUID` fields) and the
generator with `runtime.get("order", UuidV7Generator.class)` (`UUID generateUuid()`, `String generate()`); the bean
`order` is that generator. It issues no `long` ids: `generator("order")` and `stringGenerator("order")` fail, as for
`cosid80`.

| | `uuidv7` | `snowflake` | `cosid80` |
|---|---|---|---|
| Size | 128 bits (`UUID`, 36 characters) | 63 bits (`long`) | 80 bits (text) |
| Coordination | none | a machine slot (lease or static) | a machine slot (lease or static) |
| Uniqueness | probabilistic across instances (random counter start, 58 random bits) | guaranteed by the slot | guaranteed by the slot |
| Order | within the instance; across instances by millisecond | within the instance; across instances by time unit | within the instance; across instances by millisecond |
| Fits | systems that already store UUIDs, many writers without a store | `long` keys, compact indexes | text keys that need guaranteed uniqueness, more nodes |

## `segment`

| Property | Default | Meaning |
|---|---|---|
| `store` | | required: the store name |
| `step` | `100` | positive; the smallest reservation |
| `initial-offset` | `1` | non-negative; where a new key starts (its first id; never 0 by default, as in 4.x) |
| `lookahead` | `1s` | non-negative; how long the ids at hand should last; `0` disables prefetching |
| `max-batch` | `max(step × 1000, 2^20)` rounded up to `step` | positive multiple of `step`; the largest reservation |
| `reserve-timeout` | `3s` | positive; how long a caller waits for a refill; at least the store `timeout` |
| `range-ttl` | none | at least `1ms`; a range unused this long is dropped (trend increasing across instances) |

Adaptive sizing (`BatchSizer`): each reservation is `min(max-batch, roundUpToStep(rate × lookahead))`, at least `step`.
The consumption rate is measured over observation windows of at least `lookahead` so a short sub-`lookahead` burst does
not extrapolate into a full `lookahead` of traffic, and decays exponentially across idle windows (including when a
`range-ttl` expires). The ready-queue refill target is bounded by the current batch size (capped by `max-batch`), so
`max-batch` reliably caps how many ids are buffered in memory.

## `periodic-segment`

Everything of `segment`, plus:

| Property | Default | Meaning |
|---|---|---|
| `period` | | required: `YEAR`, `YEAR_MONTH` or `YEAR_MONTH_DAY` |
| `zone` | the system zone | the time zone of the periods; set it explicitly |
| `prewarm` | `1m` | non-negative; the next period is warmed up this long before the current one ends |
| `seal-after` | none | non-negative; seal a period's key this long after the period ends (a day or more is advised) |

## Codec list: `codec`

Each item is exactly one of:

| Item | Fields (default) | Notes |
|---|---|---|
| `radix` | `radix` (`62`, from 2 to 62), `width` (the digits of `Long.MAX_VALUE`), `pad-start` (`false`) | text in a base |
| `friendly` | `zone` (system; [below](#the-zone-of-friendly)), `pad-start` (`true`) | `yyyyMMddHHmmssSSS-node-seq`; time-based only |
| `prefix` | a string | |
| `suffix` | a string | |
| `date-prefix` | `pattern` (`yyyyMMdd`), `delimiter` (`-`), `source` (`ID_TIME` or `NOW`), `zone` (system) | in a periodic segment, the period prefix (its pattern comes from the period; use the `period` item's `pattern` to change it) |
| `custom` | a bean name or class name | an `IdCodec` of your own |
| `period` | `enabled` (`true`), `delimiter` (`-`), `pattern` (the period key) | periodic segment only: where the period key goes in the text (4.x `group-prefix`), and how it is written (4.x `group.pattern`) |

Rules:

- The first item turns the id into text (`radix`, `friendly`, `custom`); without one, the text is decimal and the
  modifiers apply to it.
- `prefix`, `suffix` and `date-prefix` wrap the text, in the order written.
- `periodic-segment`: either a first `date-prefix` item (the period first, the rest encode the value), or one `period`
  item where the period goes (below).
- `cosid80`: one `radix` or `friendly` item.

### The zone of `friendly`

Friendly text holds the local time without its offset, so in the hour a zone repeats when it sets its clocks back, two
ids of one node can get the same text
([why](../../guide/concepts/layout-and-codecs.md#friendly-text-and-daylight-saving-time)). With a zone that will set
its clocks back, the system zone included:

- `cosid80` **does not start**: its text is the id. The message names the zone and the fixed offset for hosts in it.
- `snowflake` starts and logs a warning: its numeric id is unique, its text is not.

Set the largest offset the zone has in the year, not a smaller one, and quote it: YAML reads a bare `+11:00` as a
number.

```yaml
cosid:
  generators:
    token:
      strategy: cosid80
      codec: [ { friendly: { zone: "+02:00" } } ]   # instead of Europe/Berlin; "-04:00" instead of America/New_York
```

- If `cosid80` already issued ids in the zone, a smaller offset, such as UTC instead of Europe/Berlin, can repeat texts
  of the last hours.
- **Without `zone`, each host used its own system zone**, and the message knows only the one that did not start. Take
  the easternmost (largest) offset that any host that issued ids has in the year: UTC, `"+00:00"`, is further east than
  `"-04:00"`, and that further east than `"-07:00"`. `"-04:00"`, named on a laptop in America/New_York, would set
  production hosts that ran in UTC four hours back and can repeat their ids.
- Runtimes that share a machine namespace, of one service or
  [of several](../../guide/concepts/slot-lease.md#ids-unique-across-services), need the same `zone` for `cosid80`, and
  for a `snowflake` of which you keep only the text, also when none of their zones sets its clocks back: an instance in
  UTC that takes over the slot of one in Asia/Shanghai can repeat its ids of the last eight hours. Nothing checks this.
- Change all instances together: stop every one on the zone before the first one on the offset starts. And **keep the
  fixed offset when you roll back to an earlier version**. In winter the clocks of the zone are behind the new offset.
  An instance on the zone, not changed yet or changed back, that starts or takes a new slot after losing its lease can
  get the slot of a stopped one on the offset and repeat ids of the last hour. While its zone is at the offset you set,
  both write the same text and nothing repeats: for hosts of one zone, that is its summer. A host in a zone further west
  is behind the offset all year, by the whole difference. The same goes for a `snowflake` of which you keep only the
  text.
- For `cosid80`, a fixed offset is the better choice also where the zone is accepted, such as `"+08:00"` for
  Asia/Shanghai. What a named zone does depends on the time zone data of the JDK: an update, often with a new base
  image, can bring a change that stops startup, or one that has already set the clocks back, and then ids of the last
  hours can repeat unnoticed.
- Summer time reads as before; in winter the text is an hour ahead of the local clock.
- Read texts written before the change with the old zone: with the new offset, those of winter decode an hour too early,
  and for `snowflake` that is another id.

### Where the period goes (periodic segments)

The 4.x `group-prefix` forms map to a `period` item. The items **before** it encode the value; the item puts the period
key and its delimiter in front of that text; the items **after** it decorate the whole text.

| 4.x `group-prefix` | 5.0 codec list | Text of `(2026, 42)` |
|---|---|---|
| `before-prefix: true` (the default): business prefix, then period, then value | `[ radix, period, prefix: "BIZ-" ]` | `BIZ-2026-000042` |
| `before-prefix: false`: period first | `[ date-prefix, radix, prefix: "BIZ-" ]`, or `[ radix, prefix: "BIZ-", period ]` | `2026-BIZ-000042` |
| `enabled: false`: no period in the text | `[ radix, period: { enabled: false }, prefix: "O" ]` | `O000042` |

```yaml
cosid:
  generators:
    invoice:
      strategy: periodic-segment
      store: db
      period: YEAR
      zone: Asia/Shanghai
      max-batch: 1000                    # bound reserved ids against the 6-digit yearly space
      codec:
        - radix: { radix: 10, width: 6, pad-start: true }
        - period: { delimiter: "-" }
        - prefix: "BIZ-"                 # BIZ-2026-000042
```

For fixed-width codecs with a small numeric space (such as 6 decimal digits), set `max-batch` (or `lookahead: 0s`) to
cap how many ids a sustained burst or restart can reserve per period.

Without the period in the text (`enabled: false`), the text cannot tell the period, so `GroupedCodec.decode` is not
supported (`UnsupportedOperationException`). A list holds at most one `period` item, and only periodic segments take
one. `cosid-migration config` converts the 4.x settings to these forms.

### How the period is written

The period key is `yyyy`, `yyyyMM` or `yyyyMMdd`. The `period` item's `pattern` writes it another way in the text, as
the 4.x `group.pattern` did:

```yaml
cosid:
  generators:
    "[trading.trade_order]":
      strategy: periodic-segment
      store: db
      period: YEAR_MONTH_DAY
      zone: Asia/Shanghai
      codec:
        - period: { pattern: yyMMdd }
        - prefix: "TO-"                  # TO-261124-1, TO-261124-2, … and TO-261125-1 the next day
```

- Only the text changes. The store keys and `GroupedId.period()` keep the preset (`20261124`), and `decode` gives them
  back. So changing `pattern` does not restart the sequence; texts written in the old pattern no longer decode.
- The pattern must tell exactly the period's date: a `YEAR_MONTH_DAY` pattern needs the year, month and day, and no
  pattern takes a field finer than its period (`yyMMdd` for `YEAR_MONTH` fails startup). It is read strictly in the
  root locale (`MMM` is `Nov` on every machine), and `yy` reads as 2000 to 2099.
- A pattern of fixed length, such as `yyMMdd`, decodes even with an empty `delimiter`; any other needs one.
- `enabled: false` with a `pattern` is a configuration error. The pattern takes the presets only: a custom `Period` set
  by a `RuntimeSpecCustomizer` has keys the codec cannot read.

::: warning Replacing a custom period
A custom `Period` that keys its periods in another pattern (`261124`) has other store keys than a preset with a
`pattern` (`20261124`). Switching from one to the other starts new keys, so the sequence of the current period starts
again: switch between two periods, with every instance stopped.
:::

### Example

```yaml
cosid:
  generators:
    default:
      strategy: snowflake
      codec: [ { radix: { radix: 62, width: 11, pad-start: true } } ]
    seconds:
      strategy: snowflake
      layout: SNOWFLAKE_S
    browser:
      strategy: snowflake
      layout: JS_SAFE_MS            # needs machine bits ≤ 3
    custom-layout:
      strategy: snowflake
      epoch: 2024-01-01T00:00:00Z
      time-bits: 41
      node-bits: 8
      seq-bits: 14
      seq-reset-threshold: 1024
      regression: { borrow-up-to: 10ms, wait-up-to: 2s }
    order:
      strategy: segment
      store: db
      step: 1000
      lookahead: 2s
      codec: [ { radix: { radix: 36 } }, { prefix: "O-" } ]
    bill:
      strategy: periodic-segment
      store: db
      period: YEAR_MONTH_DAY
      zone: Asia/Shanghai
      seal-after: 2d
      codec: [ { date-prefix: { delimiter: "" } }, { radix: { radix: 10, width: 6, pad-start: true } } ]
    token:
      strategy: cosid80
      codec: [ { friendly: { zone: "+08:00" } } ]
```
