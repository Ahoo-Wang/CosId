# @CosId Field Filling

`@CosId` marks the id field of an entity; `IdFiller` fills it from a named generator when the field is unset. Both are
part of `cosid-core` (`me.ahoo.cosid.accessor`). The [MyBatis](mybatis.md) and [Spring Data JDBC](spring-data-jdbc.md)
integrations call `IdFiller` before an insert, and you can also call it directly from your own code.

## Dependencies

`@CosId` and `IdFiller` live in `cosid-core` (included transitively by `cosid-spring-boot-starter`):

::: code-group

```kotlin [Gradle (Kotlin)]
dependencies {
    implementation(platform("me.ahoo.cosid:cosid-bom:__COSID_VERSION__"))
    implementation("me.ahoo.cosid:cosid-core") // or cosid-spring-boot-starter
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
        <artifactId>cosid-core</artifactId>
    </dependency>
</dependencies>
```

:::

## Annotating entities

`@CosId` can be placed on a field or on a class (with `field`, defaulting to `"id"`, to target an inherited field):

| Attribute | Default | Meaning |
|---|---|---|
| `value` | `"default"` | generator name in `CosIdRuntime` |
| `field` | `"id"` | target field name when `@CosId` is placed on the type |

```java
public class Order {
    @CosId                  // uses the "default" generator
    private long id;
}

public class Bill {
    @CosId("bill")          // uses the named "bill" generator
    private String id;      // encoded text via runtime.text("bill")
}

public class Event {
    @CosId("event")         // requires a uuidv7 generator
    private UUID id;
}

@CosId(value = "order", field = "orderId")   // on the type: targets an inherited field
public class LineItem extends BaseEntity<Long> { }
```

## Supported field types and unset semantics

**A field is filled only when unset**; an existing id is never overwritten.

| Field type | Considered unset when | Generated from |
|---|---|---|
| `long` / `Long` | `<= 0` or `null` | `runtime.generator(name).generate()` (`snowflake`, `segment`, `custom`) |
| `int` / `Integer` | `<= 0` or `null` | `IntIdGenerator` (range-checked; throws `IdOverflowException` past `Integer.MAX_VALUE`) |
| `String` | `null` or empty `""` | `runtime.text(name).get()` (codec for `long` strategies, `PartsCodec` for `cosid80`, `GroupedCodec` for `periodic-segment`, canonical 36-char UUID for `uuidv7`) |
| `java.util.UUID` | `null` | `UuidV7Generator.generateUuid()` (requires a `uuidv7` generator; throws `IllegalStateException` otherwise) |

Any other field type throws `IllegalStateException` on first fill.

::: warning Friendly text in `String` fields
A `String` field keeps only the text. With
[friendly text](../concepts/layout-and-codecs.md#friendly-text-and-daylight-saving-time), configure a fixed offset as
its `zone` (such as `"+08:00"` or `"+02:00"`): a zone that sets its clocks back can give two ids the same text, and a
`snowflake` generator only logs a warning.
:::

## Spring Boot and plain-Java usage

- **Spring Boot**: `CosIdAutoConfiguration` registers an `IdFiller` bean (`cosIdFiller`, backed by `runtime.filler()`)
  whenever `cosid.enabled` is `true` (default). Inject `IdFiller` directly or let MyBatis / Spring Data JDBC invoke it:

```java
@Service
public class OrderService {
    private final IdFiller idFiller;

    public OrderService(IdFiller idFiller) {
        this.idFiller = idFiller;
    }

    public Order prepare(Order order) {
        idFiller.fill(order);
        return order;
    }
}
```

- **Plain Java (without Spring)**: call `runtime.filler().fill(entity)` directly on any started `CosIdRuntime`:

```java
try (CosIdRuntime runtime = CosIdRuntime.start(spec, options)) {
    Order order = new Order();
    runtime.filler().fill(order);
}
```

## Accessor resolution and caveats

- **Zero registration**: each entity class's accessor is resolved on first use and cached per class in a `ClassValue`
  as `MethodHandle`s (4.x's accessor registry and classpath scanner are gone). An entity whose class has no `@CosId`
  is left untouched.
- **Inheritance & generics**: superclasses are searched up to `Object`, and generic type variables (such as
  `BaseEntity<Long>`) are resolved through parameterized superclasses. A class may declare at most one `@CosId` target;
  `static` fields are rejected.
- **Getters & setters**: accessible `get<Field>()` and `set<Field>(...)` methods are preferred over direct field access.
  Among overloaded setters, the one accepting the most specific type wins; ambiguous setters throw
  `IllegalStateException`. A `final` field without a setter throws `IllegalStateException`.
- **JPMS & GraalVM Native Image**: if an entity has no accessible getter/setter and lives in a named Java module, open
  its package to `me.ahoo.cosid.core` so direct field access succeeds. In a GraalVM native image, register reflection
  hints for your entity classes' `@CosId` fields, getters, and setters (for example with
  `@RegisterReflectionForBinding` or a `RuntimeHintsRegistrar`), because `CosIdRuntimeHints` only covers CosId's own
  classes.
