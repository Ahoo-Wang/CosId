# @CosId 字段填充

`@CosId` 标记实体的 ID 字段；`IdFiller` 在字段未设置时从指定名称的生成器为其填充 ID。两者均位于 `cosid-core`
（`me.ahoo.cosid.accessor`）。[MyBatis](mybatis.md) 与 [Spring Data JDBC](spring-data-jdbc.md) 集成会在插入前调用
`IdFiller`，你也可以在业务代码中直接调用它。

## 依赖

`@CosId` 与 `IdFiller` 位于 `cosid-core`（`cosid-spring-boot-starter` 已传递引入）：

::: code-group

```kotlin [Gradle (Kotlin)]
dependencies {
    implementation(platform("me.ahoo.cosid:cosid-bom:__COSID_VERSION__"))
    implementation("me.ahoo.cosid:cosid-core") // 或 cosid-spring-boot-starter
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

## 标注实体

`@CosId` 可以标在字段上，也可以标在类上（通过 `field` 指定继承来的字段名，默认为 `"id"`）：

| 属性 | 默认值 | 含义 |
|---|---|---|
| `value` | `"default"` | `CosIdRuntime` 中的生成器名称 |
| `field` | `"id"` | `@CosId` 标注在类型上时，目标字段的名称 |

```java
public class Order {
    @CosId                  // 使用 "default" 生成器
    private long id;
}

public class Bill {
    @CosId("bill")          // 使用名为 "bill" 的生成器
    private String id;      // 经 runtime.text("bill") 生成编码文本
}

public class Event {
    @CosId("event")         // 需要 uuidv7 生成器
    private UUID id;
}

@CosId(value = "order", field = "orderId")   // 标注在类型上：指向继承的字段
public class LineItem extends BaseEntity<Long> { }
```

## 支持的字段类型与未设置判定

**字段仅在未设置时才填充**；已有值永远不会被覆盖。

| 字段类型 | 判定为未设置的条件 | ID 来源 |
|---|---|---|
| `long` / `Long` | `<= 0` 或 `null` | `runtime.generator(name).generate()`（`snowflake`、`segment`、`custom`） |
| `int` / `Integer` | `<= 0` 或 `null` | `IntIdGenerator`（检查范围，超出 `Integer.MAX_VALUE` 抛出 `IdOverflowException`） |
| `String` | `null` 或空字符串 `""` | `runtime.text(name).get()`（`long` 策略经编解码器，`cosid80` 经 `PartsCodec`，`periodic-segment` 经 `GroupedCodec`，`uuidv7` 为 36 字符规范 UUID） |
| `java.util.UUID` | `null` | `UuidV7Generator.generateUuid()`（要求 `uuidv7` 生成器，否则抛出 `IllegalStateException`） |

其他字段类型会在首次填充时抛出 `IllegalStateException`。

::: warning `String` 字段中的 friendly 文本
`String` 字段只保存文本。使用[friendly 文本](../concepts/layout-and-codecs.md#friendly-文本与夏令时)时，请将 `zone`
设为固定偏移量（如 `"+08:00"` 或 `"+02:00"`）：会回拨的时区可能让两个 ID 得到相同的文本，而 `snowflake` 对此只记录警告。
:::

## Spring Boot 与纯 Java 用法

- **Spring Boot**：只要 `cosid.enabled` 为 `true`（默认），`CosIdAutoConfiguration` 会注册 `IdFiller` Bean
  （`cosIdFiller`，即 `runtime.filler()`）。可直接注入 `IdFiller`，或交由 MyBatis / Spring Data JDBC 自动触发：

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

- **纯 Java（不使用 Spring）**：在任意已启动的 `CosIdRuntime` 上直接调用 `runtime.filler().fill(entity)`：

```java
try (CosIdRuntime runtime = CosIdRuntime.start(spec, options)) {
    Order order = new Order();
    runtime.filler().fill(order);
}
```

## 访问器解析与注意事项

- **无需注册**：每个实体类的访问器在首次使用时解析，并以 `MethodHandle` 形式缓存在 `ClassValue` 中（4.x 的访问器注册表与扫描器已移除）。
  没有 `@CosId` 的实体类会保持原样不做处理。
- **继承与泛型**：沿父类向上搜索直至 `Object`，并通过参数化父类解析泛型类型变量（如 `BaseEntity<Long>`）。一个类最多声明一个 `@CosId` 目标；
  拒绝 `static` 字段。
- **Getter 与 Setter**：存在可访问的 `get<Field>()` 与 `set<Field>(...)` 时优先调用它们，否则直接访问字段。存在重载 setter 时选择参数类型最具体的一个；
  存在歧义时抛出 `IllegalStateException`。没有 setter 的 `final` 字段会抛出 `IllegalStateException`。
- **JPMS 与 GraalVM 原生镜像**：若实体没有可访问的 getter/setter 且位于具名 Java 模块中，需将该包 `opens` 给 `me.ahoo.cosid.core` 以允许直接访问字段。
  在 GraalVM 原生镜像中，需为业务实体类的 `@CosId` 字段、getter 与 setter 注册反射提示（例如使用 `@RegisterReflectionForBinding` 或
  `RuntimeHintsRegistrar`），因为 `CosIdRuntimeHints` 只覆盖 CosId 自身的类。
