# ID Recipes

Ready-made `cosid.*` configurations for common ids. Each assumes the stores and machine slot of
[Getting Started](getting-started.md); combine as many as you need in one runtime.

## Primary keys

```yaml
cosid:
  generators:
    default:                       # a 63-bit, time-ordered BIGINT
      strategy: snowflake
```

A dense, strictly increasing `BIGINT` per table, one store write per range:

```yaml
    order:
      strategy: segment
      store: db
```

## Ids for JavaScript clients

A 53-bit Snowflake fits a JavaScript `number` (at most 8 slots, so `machine.leased.bits: 3`):

```yaml
cosid:
  machine:
    leased: { store: db, bits: 3 }
  generators:
    default:
      strategy: snowflake
      layout: JS_SAFE_MS
```

Or keep 63 bits and serialize them as JSON strings with Jackson's [`@AsString`](integrations/jackson.md).

## Short text ids

```yaml
    short-link:
      strategy: snowflake
      codec: [ { radix: { radix: 62, width: 11, pad-start: true } } ]     # 11 characters, sortable
    coupon:
      strategy: segment
      store: db
      codec: [ { radix: { radix: 36 } }, { prefix: "C" } ]                # C1, C2, … CA, …
```

## Readable trace ids

```yaml
    trace:
      strategy: snowflake
      codec: [ { friendly: { zone: "+08:00" } } ]                         # 20261027153012123-0003-0017
```

`codec.decode(text)` (on the generator's `IdCodec` / `Friendly`) reads them back; `layout.unpack(id)` returns the parts
of a numeric id. If you keep only the friendly text as a key, always use a fixed offset (never a zone that observes
daylight saving time); see [friendly text and daylight saving time](concepts/layout-and-codecs.md#friendly-text-and-daylight-saving-time).

## Business numbers with a date

Order numbers that carry the day they were issued, with no reset:

```yaml
    order-no:
      strategy: segment
      store: db
      codec:
        - radix: { radix: 10, width: 8, pad-start: true }
        - date-prefix: { pattern: yyyyMMdd, delimiter: "", source: NOW, zone: Asia/Shanghai }   # 2026102700000042
```

Bill numbers that restart every day:

```yaml
    bill:
      strategy: periodic-segment
      store: db
      period: YEAR_MONTH_DAY
      zone: Asia/Shanghai
      seal-after: 2d
      codec:
        - date-prefix: { delimiter: "-" }
        - radix: { radix: 10, width: 6, pad-start: true }                # 20261027-000042
```

Read the formatted text with `runtime.text("bill").get()`, or let `@CosId` fill a `String` field. To place the period
after a business prefix or format it with a custom pattern such as `yyMMdd` while keeping the preset store key, use the
`period` codec item (see [Periodic segments](concepts/segment.md)).

## More than 64 bits

```yaml
    token:
      strategy: cosid80                                                   # 44-bit ms, 20-bit node, 16-bit sequence
      codec: [ { radix: { radix: 62 } } ]
```

Read the text with `runtime.text("token").get()` (or inject `PartsIdGenerator` for `IdParts`). If you choose
`friendly` instead of `radix` on `cosid80`, set a fixed-offset `zone` (such as `"+08:00"` or `"UTC"`): the runtime
refuses to start `cosid80` with `friendly` in a zone that sets its clocks back.

## Ids unique across services

Use a [named machine](concepts/slot-lease.md#ids-unique-across-services) in a shared namespace so multiple services
never collide on the same node slot:

```yaml
cosid:
  namespace: ${spring.application.name}
  machines:
    global:
      namespace: global-ids
      leased: { store: cache, bits: 12 }                                  # shared pool across all participating services
  generators:
    global-id:
      strategy: cosid80
      machine: global
```

## Time-ordered UUIDs (no store or machine slot)

```yaml
cosid:
  generators:
    event-id:
      strategy: uuidv7                                                    # RFC 9562 UUIDv7, monotonic per instance
```

Read as `UUID` via `UuidV7Generator.generateUuid()` (or an `@CosId` `UUID` field), or as canonical 36-character
lowercase text via `runtime.text("event-id").get()` (or an `@CosId` `String` field). Note that its random bits come
from `ThreadLocalRandom`: they are unique, not cryptographically unpredictable—never use a UUIDv7 as a secret or bearer
token.

## Second-precision ids

```yaml
    event:
      strategy: snowflake
      layout: SNOWFLAKE_S                                                 # 31-bit seconds, 22-bit sequence
```

## `int` ids

```java
IntIdGenerator small = IdGenerators.toInt(runtime.generator("order"));   // IdOverflowException past Integer.MAX_VALUE
```

An `int` (or `Integer`) field annotated `@CosId` is range checked the same way.

## Trend-increasing segments across instances

Several instances each hold their own range, so ids from different instances interleave. `range-ttl` bounds how stale a
held range may get:

```yaml
    order:
      strategy: segment
      store: db
      range-ttl: 1m
```

## No database at all

A slot the deployment keeps unique (such as a Kubernetes StatefulSet ordinal), and no store:

```yaml
cosid:
  machine:
    static:
      slot: ${POD_ORDINAL}
      state-file: /var/lib/cosid/state
  generators:
    default:
      strategy: snowflake
```

## Ids for other languages

Run [cosid-server](server.md) with `cosid.server.ids.enabled: true`, and call `GET /ids/{generator}?count=100` (for
`long` ids) or `GET /ids/{generator}/strings?count=100` (for text ids of any strategy) with a bearer token.
