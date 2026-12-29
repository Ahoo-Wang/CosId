# Jackson

`cosid-jackson` (package `me.ahoo.cosid.jackson`) provides `@AsString` for **Jackson 3** (`tools.jackson`): it
serializes a `long` / `Long` id as JSON text and deserializes it back, so JavaScript clients (whose `Number` precision
ends at 2⁵³ − 1) never round 63-bit IDs.

Jackson 3 only: Jackson 2 (`com.fasterxml.jackson.databind`) is not supported.

## Dependencies

::: code-group

```kotlin [Gradle (Kotlin)]
dependencies {
    implementation(platform("me.ahoo.cosid:cosid-bom:__COSID_VERSION__"))
    implementation("me.ahoo.cosid:cosid-jackson")
    // optional: cosid-spring-boot-starter when using @AsString(generator = "...") in Spring Boot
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
        <artifactId>cosid-jackson</artifactId>
    </dependency>
</dependencies>
```

:::

## Usage and `@AsString` attributes

Place `@AsString` on a `long` / `Long` field or getter/setter method:

```java
@AsString long id;                                                    // radix 62, 11 digits, padded (as in 4.x)
@AsString(generator = "order") long orderId;                          // the codec of generator "order"
@AsString(codec = Codec.TO_STRING) long a;                            // decimal text
@AsString(radix = 36, width = 13, padStart = false) long b;
@AsString(codec = Codec.FRIENDLY, layout = Preset.SNOWFLAKE_S, zone = "+08:00") long c;
@AsString(codec = Codec.FRIENDLY, timeBits = 41, nodeBits = 5, seqBits = 17, epoch = 1700000000000L, zone = "+08:00") long d;
```

| Attribute | Default | Applies to | Meaning |
|---|---|---|---|
| `generator` | `""` | runtime codec | generator name in `CosIdRuntime` whose `IdCodec` encodes/decodes; must not be combined with non-default inline attributes |
| `codec` | `Codec.RADIX` | inline | `Codec.TO_STRING` (decimal), `Codec.RADIX` (`Radix`), or `Codec.FRIENDLY` (`Friendly`) |
| `radix` | `62` | `Codec.RADIX` | base, 2 to 62 |
| `width` | `0` | `Codec.RADIX` | digit width; `0` uses the full width a `long` takes in `radix` (e.g. 11 for base 62) |
| `padStart` | `true` | `Codec.RADIX`, `Codec.FRIENDLY` | pads with leading zeros to the full width |
| `layout` | `Preset.SNOWFLAKE_MS` | `Codec.FRIENDLY` | layout preset (`SNOWFLAKE_MS`, `SNOWFLAKE_S`, `JS_SAFE_MS`, `JS_SAFE_S`) |
| `timeBits` | `0` | `Codec.FRIENDLY` | overrides preset's time bits (set `timeBits`, `nodeBits`, `seqBits` all three together or none) |
| `nodeBits` | `-1` | `Codec.FRIENDLY` | overrides preset's node bits |
| `seqBits` | `0` | `Codec.FRIENDLY` | overrides preset's sequence bits |
| `epoch` | `-1` | `Codec.FRIENDLY` | overrides preset's epoch in Unix milliseconds |
| `zone` | `""` | `Codec.FRIENDLY` | time zone id (empty uses the system default; prefer a fixed offset) |

## Spring Boot and programmatic wiring

- **Inline codecs need no module**: `@AsString` is meta-annotated with `@JacksonAnnotationsInside`, `@JsonSerialize`,
  and `@JsonDeserialize`, so any Jackson 3 `JsonMapper` handles inline `TO_STRING`, `RADIX`, and `FRIENDLY` out of the
  box.
- **`@AsString(generator = "...")` needs `CosIdJacksonModule`**:
  - **Spring Boot**: `CosIdIntegrationsConfiguration` automatically registers a `CosIdJacksonModule` bean backed by
    `CosIdRuntime` whenever `cosid-jackson` and Jackson 3 (`tools.jackson.databind.JacksonModule`) are on the classpath
    and `cosid.enabled` is `true` (default). There is no separate `cosid.jackson.*` toggle.
  - **Plain Java (without Spring)**: register `CosIdJacksonModule` on your `JsonMapper`:

```java
JsonMapper mapper = JsonMapper.builder()
    .addModule(new CosIdJacksonModule(runtime))
    .build();
```

You can also construct `new CosIdJacksonModule(name -> ...)` with a custom `Function<String, IdCodec>` for tests or
non-runtime lookups.

## Supported types, reading rules, and caveats

- **Supported types**: `long` and `Long` (root values or container elements without an `@AsString` property default to
  decimal text).
- **Polymorphic typing**: `AsStringSerializer` and `AsStringDeserializer` implement `serializeWithType` and
  `deserializeWithType`, so `@JsonTypeInfo` wrappers (`WRAPPER_ARRAY`, `PROPERTY`, `WRAPPER_OBJECT`) round-trip through
  the codec.
- **Deserialization rules**:
  - A JSON string is decoded through the configured codec; unparseable text is reported through Jackson's
    `handleWeirdStringValue` (client error / `InvalidFormatException`).
  - A JSON integer number is accepted when the codec round-trips it identically (`codec.decode(codec.encode(id)) == id`).
  - An empty string `""` reads as `null` for `Long`; for primitive `long`, both `null` and `""` follow Jackson's
    `DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES` (input mismatch error when enabled, `0L` otherwise).

::: warning `Codec.FRIENDLY` and daylight saving time
`Codec.FRIENDLY` writes the local time without its offset, in the system zone unless `zone` is set. In a zone that sets
its clocks back, two different ids can have the same text in the repeated hour, and one of them reads back as the other.
Nothing checks this, not even at startup: set a fixed offset, such as `zone = "+02:00"` for Europe/Berlin
([why, and which one](../concepts/layout-and-codecs.md#friendly-text-and-daylight-saving-time)). Texts written before
such a change — including those clients still hold — can then read back as other ids (here, winter texts decode an hour
too early).
:::

## From 4.x

The attributes of `@AsString` were renamed:

| 4.x | 5.0 |
|---|---|
| `value` (`AsString.Type`) | `codec` (`AsString.Codec`) |
| `Type.TO_STRING`, `Type.RADIX` | `Codec.TO_STRING`, `Codec.RADIX` |
| `Type.FRIENDLY_ID` | `Codec.FRIENDLY` |
| `radixCharSize` | `width` (`0`, the default, for as many digits as a `long` takes in the radix) |
| `radixPadStart` | `padStart` |
| `timestampBit`, `machineBit`, `sequenceBit` | `timeBits`, `nodeBits`, `seqBits` (all three or none) |
| `epoch` | `epoch` (unset: the epoch of `layout`) |
| — | `generator`, `radix` (62 by default), `layout`, `zone` |

The friendly text changed its default: 4.x `FRIENDLY_ID` did not pad the node and the sequence (`…-1-5`), 5.0
`Codec.FRIENDLY` pads them (`…-0001-0005`). To keep the 4.x text, write `padStart = false`. Both forms decode.
