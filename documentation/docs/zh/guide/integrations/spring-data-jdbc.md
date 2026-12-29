# Spring Data JDBC

`CosIdBeforeConvertCallback`（artifact `cosid-spring-data-jdbc`，包 `me.ahoo.cosid.spring.data.jdbc`）是一个 Spring Data
`BeforeConvertCallback<Object>`，在聚合为持久化而转换之前填充 `@CosId` 与 `@Id` 属性。

## 依赖

::: code-group

```kotlin [Gradle (Kotlin)]
dependencies {
    implementation(platform("me.ahoo.cosid:cosid-bom:__COSID_VERSION__"))
    implementation("me.ahoo.cosid:cosid-spring-boot-starter")
    implementation("me.ahoo.cosid:cosid-spring-data-jdbc")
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
        <artifactId>cosid-spring-boot-starter</artifactId>
    </dependency>
    <dependency>
        <groupId>me.ahoo.cosid</groupId>
        <artifactId>cosid-spring-data-jdbc</artifactId>
    </dependency>
</dependencies>
```

:::

## Spring Boot 自动装配

::: warning 默认关闭（`cosid.jdbc.enabled=false`）
与其他集成不同，Spring Data JDBC 的 ID 填充**默认关闭**（与 4.x 一致）：由数据库生成的 `@Id`（`AUTO_INCREMENT`、`IDENTITY` 或序列）
不应被静默覆盖，且回调会在每次聚合转换时执行。当 `cosid-spring-data-jdbc` 位于 classpath 上而 `cosid.jdbc.enabled` 未设为 `true` 时，
CosId 会在启动时记录一条 `INFO` 提示。
:::

| 属性 | 默认值 | 含义 |
|---|---|---|
| `cosid.jdbc.enabled` | `false` | 是否注册 `CosIdBeforeConvertCallback` Bean（受 `@ConditionalOnMissingBean` 控制） |
| `cosid.jdbc.id-generator` | `default` | 未标注 `@CosId` 的空 `@Id` 属性所使用的生成器 |

```yaml
cosid:
  jdbc:
    enabled: true
    id-generator: default
```

## `@Id` 与 `@CosId` 的协作规则

在 Spring Data JDBC 转换聚合前，`CosIdBeforeConvertCallback` 按以下规则处理：

1. **若 `@Id` 属性带有 `@CosId`**（直接标注在属性上，或通过类级 `@CosId(field = ...)` 指向该 `@Id` 属性名），
   回调会通过 Spring Data 的 `PersistentPropertyAccessor` 使用该 `@CosId` 生成器填充 `@Id`。因为走的是 Spring Data 属性访问器，
   **不可变聚合（Java `record` 与带 `with*` 方法的类）** 也能正确返回新实例。
2. **否则**，回调先调用 `runtime.filler().fill(aggregate)` 填充其他非 `@Id` 的 `@CosId` 字段，再用 `cosid.jdbc.id-generator`
   （默认 `"default"`）填充未设置的 `@Id` 属性。

```java
// 1. 可变实体：@Id 由 cosid.jdbc.id-generator（"default"）填充
public class Order {
    @Id
    private Long id;
    private String item;
}

// 2. 不可变 Java record：@Id 搭配 @CosId 会返回新的 record 实例
public record Invoice(
    @Id @CosId("invoice") String id,
    long amount
) { }

// 3. 独立的 @Id 与 @CosId 业务键
public class Shipment {
    @Id
    private Long id;              // 由 cosid.jdbc.id-generator 填充
    @CosId("tracking")
    private String trackingNo;    // 由 runtime.filler() 填充
}
```

## 支持的 ID 类型与未设置判定

| ID 类型 | 判定为未设置的条件 | ID 来源 |
|---|---|---|
| `long` / `Long` | `<= 0` 或 `null` | `runtime.generator(name).generate()` |
| `int` / `Integer` | `<= 0` 或 `null` | `IntIdGenerator`（检查范围，超出 `Integer.MAX_VALUE` 抛出 `IdOverflowException`） |
| `String` | `null` 或空字符串 `""` | `runtime.text(name).get()`（适用于所有策略） |
| `java.util.UUID` | `null` | `UuidV7Generator.generateUuid()`（要求 `uuidv7` 生成器，否则抛出 `IllegalStateException`） |

当 `@Id` 为其他类型时：若同时标注了 `@CosId` 会抛出 `IllegalStateException`；若仅有 `@Id` 则保持原样交给应用自行处理。

::: warning `String` ID 中的 friendly 文本
如果 `String` 类型的 `@Id` 或 `@CosId` 使用[friendly 文本](../concepts/layout-and-codecs.md#friendly-文本与夏令时)，
请将 `zone` 设为固定偏移量，避免时钟回拨产生重复文本 ID。
:::

## 编程式装配

可以自行注册 `CosIdBeforeConvertCallback`（在 Spring 中会通过 `@ConditionalOnMissingBean` 取代自动装配的 Bean）：

```java
@Bean
CosIdBeforeConvertCallback cosIdBeforeConvertCallback(CosIdRuntime runtime, RelationalMappingContext mappingContext) {
    return new CosIdBeforeConvertCallback(runtime, mappingContext, "order");
}
```

## 注意事项

- **Spring Data JDBC 的 `isNew` 判定**：Spring Data JDBC 会把预先赋予 `@Id` 的聚合视为已存在行（执行 `UPDATE` 而非 `INSERT`），
  除非实现 `Persistable<ID>` 或改用 `JdbcAggregateTemplate.insert(...)`。因为 `BeforeConvertCallback` 在 `save(...)` 判定 `isNew`
  之后执行，初始 `@Id` 为 `null` / `0` 的新建聚合会正确执行 `INSERT`；若在调用 `save(...)` 前手动赋了 ID，请实现 `Persistable`
  或使用 `JdbcAggregateTemplate.insert`。
- **反射与 GraalVM 原生镜像**：非 `@Id` 的 `@CosId` 字段经由 [`IdFiller`](annotation.md#访问器解析与注意事项) 填充，
  构建原生镜像时需为这些实体字段注册反射提示。
