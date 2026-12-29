# Jackson

`cosid-jackson`（包 `me.ahoo.cosid.jackson`）为 **Jackson 3**（`tools.jackson`）提供 `@AsString`：将 `long` / `Long` ID
序列化为 JSON 文本并反序列化回长整型，避免 JavaScript 客户端（`Number` 精度止于 2⁵³ − 1）对 63 位 ID 产生精度丢失。

只支持 Jackson 3：不支持 Jackson 2（`com.fasterxml.jackson.databind`）。

## 依赖

::: code-group

```kotlin [Gradle (Kotlin)]
dependencies {
    implementation(platform("me.ahoo.cosid:cosid-bom:__COSID_VERSION__"))
    implementation("me.ahoo.cosid:cosid-jackson")
    // 可选：在 Spring Boot 中使用 @AsString(generator = "...") 时引入 cosid-spring-boot-starter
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

## 用法与 `@AsString` 属性

将 `@AsString` 标注在 `long` / `Long` 字段或 getter/setter 方法上：

```java
@AsString long id;                                                    // 62 进制、11 位、左侧补零（与 4.x 相同）
@AsString(generator = "order") long orderId;                          // 使用生成器 "order" 的编解码器
@AsString(codec = Codec.TO_STRING) long a;                            // 十进制文本
@AsString(radix = 36, width = 13, padStart = false) long b;
@AsString(codec = Codec.FRIENDLY, layout = Preset.SNOWFLAKE_S, zone = "+08:00") long c;
@AsString(codec = Codec.FRIENDLY, timeBits = 41, nodeBits = 5, seqBits = 17, epoch = 1700000000000L, zone = "+08:00") long d;
```

| 属性 | 默认值 | 适用范围 | 含义 |
|---|---|---|---|
| `generator` | `""` | 运行时编解码器 | `CosIdRuntime` 中用于编解码的生成器名；不可与非默认内联属性同时设置 |
| `codec` | `Codec.RADIX` | 内联 | `Codec.TO_STRING`（十进制）、`Codec.RADIX`（`Radix`）或 `Codec.FRIENDLY`（`Friendly`） |
| `radix` | `62` | `Codec.RADIX` | 进制，2 到 62 |
| `width` | `0` | `Codec.RADIX` | 位数；`0` 表示该进制下 `long` 所需的完整位数（如 62 进制为 11 位） |
| `padStart` | `true` | `Codec.RADIX`、`Codec.FRIENDLY` | 是否以 `0` 左侧补齐至完整位数 |
| `layout` | `Preset.SNOWFLAKE_MS` | `Codec.FRIENDLY` | 布局预设（`SNOWFLAKE_MS`、`SNOWFLAKE_S`、`JS_SAFE_MS`、`JS_SAFE_S`） |
| `timeBits` | `0` | `Codec.FRIENDLY` | 覆盖预设的时间位数（`timeBits`、`nodeBits`、`seqBits` 须三者同设或全不设） |
| `nodeBits` | `-1` | `Codec.FRIENDLY` | 覆盖预设的节点位数 |
| `seqBits` | `0` | `Codec.FRIENDLY` | 覆盖预设的序列位数 |
| `epoch` | `-1` | `Codec.FRIENDLY` | 覆盖预设的 epoch（Unix 毫秒时间戳） |
| `zone` | `""` | `Codec.FRIENDLY` | 时区 ID（空字符串表示系统默认时区；建议设为固定偏移量） |

## Spring Boot 与编程式装配

- **内联编解码器不需要注册 module**：`@AsString` 已组合标注 `@JacksonAnnotationsInside`、`@JsonSerialize` 与
  `@JsonDeserialize`，任意 Jackson 3 `JsonMapper` 均开箱即用内联的 `TO_STRING`、`RADIX` 与 `FRIENDLY`。
- **`@AsString(generator = "...")` 需要 `CosIdJacksonModule`**：
  - **Spring Boot**：只要 `cosid-jackson` 与 Jackson 3（`tools.jackson.databind.JacksonModule`）位于 classpath 上且
    `cosid.enabled` 为 `true`（默认），`CosIdIntegrationsConfiguration` 会自动注册绑定 `CosIdRuntime` 的
    `CosIdJacksonModule` Bean。无单独的 `cosid.jackson.*` 开关。
  - **纯 Java（不使用 Spring）**：在 `JsonMapper` 上注册 `CosIdJacksonModule`：

```java
JsonMapper mapper = JsonMapper.builder()
    .addModule(new CosIdJacksonModule(runtime))
    .build();
```

测试或非运行时查找场景也可使用 `new CosIdJacksonModule(name -> ...)` 传入自定义 `Function<String, IdCodec>`。

## 支持的类型、读取规则与注意事项

- **支持的类型**：`long` 与 `Long`（没有 `@AsString` 属性上下文的根值或容器元素默认按十进制文本处理）。
- **多态类型支持**：`AsStringSerializer` 与 `AsStringDeserializer` 实现了 `serializeWithType` 与 `deserializeWithType`，
  因此 `@JsonTypeInfo` 包装（`WRAPPER_ARRAY`、`PROPERTY`、`WRAPPER_OBJECT`）可经编解码器正确往返。
- **反序列化规则**：
  - JSON 字符串经配置的编解码器解码；无法解析的文本通过 Jackson 的 `handleWeirdStringValue` 报告（客户端错误 / `InvalidFormatException`）。
  - JSON 整数在编解码器能够无损往返（`codec.decode(codec.encode(id)) == id`）时也会被接受。
  - 空字符串 `""` 对 `Long` 读作 `null`；对原生 `long`，`null` 与 `""` 均遵循 Jackson 的
    `DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES`（启用时报告输入不匹配错误，否则返回 `0L`）。

::: warning `Codec.FRIENDLY` 与夏令时
`Codec.FRIENDLY` 写出不带偏移量的本地时间；不设置 `zone` 时使用系统时区。时区把时钟往回拨时，重复的那一小时里两个不同的 ID
可能写成相同的文本，其中一个会被读回成另一个。这一点没有任何检查，启动时也不检查：请设置固定偏移量，例如 Europe/Berlin 用
`zone = "+02:00"`（[原因与如何选择](../concepts/layout-and-codecs.md#friendly-文本与夏令时)）。更改之前写出的文本（包括客户端手中的）
此后可能被读回成另一个 ID：在这个例子里是冬令时的文本，会早一小时。
:::

## 从 4.x 迁移

`@AsString` 的属性已改名：

| 4.x | 5.0 |
|---|---|
| `value`（`AsString.Type`） | `codec`（`AsString.Codec`） |
| `Type.TO_STRING`、`Type.RADIX` | `Codec.TO_STRING`、`Codec.RADIX` |
| `Type.FRIENDLY_ID` | `Codec.FRIENDLY` |
| `radixCharSize` | `width`（默认 `0`，即该进制下 `long` 所需的位数） |
| `radixPadStart` | `padStart` |
| `timestampBit`、`machineBit`、`sequenceBit` | `timeBits`、`nodeBits`、`seqBits`（三者都设或都不设） |
| `epoch` | `epoch`（不设时取 `layout` 的 epoch） |
| — | `generator`、`radix`（默认 62）、`layout`、`zone` |

friendly 文本的默认值变了：4.x 的 `FRIENDLY_ID` 不给节点号和序列补零（`…-1-5`），5.0 的 `Codec.FRIENDLY` 补零（`…-0001-0005`）。
要保持 4.x 的文本，请写 `padStart = false`。两种形式都能解析。
