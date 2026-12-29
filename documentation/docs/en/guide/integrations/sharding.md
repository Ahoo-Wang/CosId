# Sharding Algorithms

`cosid-sharding` keeps the 4.x sharding algorithms (D7) and releases them with every major version. They decide
which physical table, or database, a sharding value goes to, and which ones a range query has to visit. The module
depends on `cosid-core` only.

## Dependencies

::: code-group

```kotlin [Gradle (Kotlin)]
dependencies {
    implementation(platform("me.ahoo.cosid:cosid-bom:__COSID_VERSION__"))
    implementation("me.ahoo.cosid:cosid-sharding")
}
```

```xml [Maven]
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>me.ahoo.cosid</groupId>
            <artifactId>cosid-bom</artifactId>
            <version>__COSID_VERSION__</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>
<dependencies>
    <dependency>
        <groupId>me.ahoo.cosid</groupId>
        <artifactId>cosid-sharding</artifactId>
    </dependency>
</dependencies>
```

:::

## Core interface

```java
public interface Sharding<T extends Comparable<? super T>> extends PreciseSharding<T>, RangeSharding<T> {
    String sharding(T shardingValue);                         // one value → one node
    Collection<String> sharding(ShardingRange<T> range);      // a range → the nodes it touches
    Collection<String> getEffectiveNodes();
}
```

## ModCycle: modulo sharding

`ModCycle<T extends Number & Comparable<T>>` maps `Math.floorMod(value.longValue(), divisor)` to `{prefix}{index}`. A
range visits only the nodes it covers, and all of them once it spans `divisor` values. Negative values route like any
other, so a range without a lower bound (`atMost`, `lessThan`) visits every node. `BigInteger` and `BigDecimal` ranges
are not truncated to a `long`: a range visits the node of each value in it (a `BigDecimal`, which routes by its integer
part, perhaps one more).

<p align="center"><img src="/assets/design/CosIdModShardingAlgorithm.png" alt="ModCycle"/></p>

```java
ModCycle<Long> orders = new ModCycle<>(4, "t_order_");
orders.sharding(10L);                                     // t_order_2
orders.sharding(ShardingRange.closed(1L, 2L));            // [t_order_1, t_order_2]
orders.sharding(ShardingRange.atLeast(0L));               // all four
```

## IntervalTimeline: time interval sharding

`IntervalTimeline` cuts an effective time range into intervals of an `IntervalStep` (a `ChronoUnit` and an amount).
Each interval is a node named `{prefix}{suffix}`, the suffix formatted by a `DateTimeFormatter`. Finding a node is
arithmetic, not a search.

<p align="center"><img src="/assets/design/CosIdIntervalShardingAlgorithm.png" alt="IntervalTimeline"/></p>

```java
IntervalTimeline logs = new IntervalTimeline("t_log_",
    ShardingRange.closed(LocalDateTime.of(2026, 1, 1, 0, 0), LocalDateTime.of(2026, 12, 31, 23, 59)),
    IntervalStep.of(ChronoUnit.MONTHS), DateTimeFormatter.ofPattern("yyyyMM"));
logs.sharding(LocalDateTime.of(2026, 10, 27, 12, 0));    // t_log_202610
```

An effective interval that holds no valid time throws `IllegalArgumentException` on construction. A value outside the
effective range is rejected (`IllegalArgumentException`); a range outside it gets no node. An open upper endpoint on
the start of an interval (`closedOpen(2026-01-01, 2026-02-01)` by month) leaves that interval out: it holds no valid
time, so it is no effective node.

### Convertors

The interval algorithm shards a `LocalDateTime`. A convertor turns the column value into one:

| Convertor | Accepts |
|---|---|
| `StandardLocalDateTimeConvertor(zone, isSecondTs, formatter)` | `LocalDateTime`, `ZonedDateTime`, `OffsetDateTime`, `Instant`, `LocalDate`, `java.sql.Date` (date at midnight), `Date` (`Timestamp` as its instant), `YearMonth`, `Year`, an epoch `Long` (milliseconds, or seconds when `isSecondTs`), a `String` in the formatter's pattern (`java.sql.Time` is rejected with `IllegalArgumentException`) |
| `SnowflakeLocalDateTimeConvertor(layout, zone[, codec])` | a Snowflake id, `Long` or text (`RADIX62_PAD_START`: base 62, 11 digits, padded by default): the time it was issued, through `Layout.unpack` |

So a table sharded by month can be keyed by the Snowflake id alone:

```java
var issued = new SnowflakeLocalDateTimeConvertor(Layout.SNOWFLAKE_MS, ZoneId.of("Asia/Shanghai"));
logs.sharding(issued.toLocalDateTime(orderId));
```

## CachedSharding

`new CachedSharding<>(sharding)` caches the range results of another algorithm. It is bounded: by default it keeps up
to `DEFAULT_MAXIMUM_SIZE` (10 000) ranges and empties itself once full, so lookups take no lock.

The node collections an algorithm returns (`ExactCollection`) are read-only (`UnsupportedOperationException` on `add`,
`remove`, `clear`): they are often its effective nodes or a cached range, shared by every caller. Copy one to change it.

## Changes from 4.x

- `ShardingRange` replaces Guava's `Range`. It keeps Guava's factory names (`closed`, `open`, `closedOpen`,
  `openClosed`, `atLeast`, `atMost`, `greaterThan`, `lessThan`, `all`, `singleton`) and semantics, so porting is a
  rename. `BoundType` is `me.ahoo.cosid.sharding.BoundType`.
- `SnowflakeLocalDateTimeConvertor` takes a `Layout` and a zone instead of a `SnowflakeIdStateParser`.
- `cosid-sharding` no longer depends on Guava or Lombok.
- ShardingSphere ships its own CosId-based algorithms; they are maintained in ShardingSphere, not here.
