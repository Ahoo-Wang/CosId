# Flowable

`FlowableIdGenerator`（artifact `cosid-flowable`，包 `me.ahoo.cosid.flowable`）基于 `CosIdRuntime` 实现 Flowable 的
`org.flowable.common.engine.impl.cfg.IdGenerator`，使 Flowable 的流程、任务与执行实例 ID 来自任意配置的 CosId 生成器文本 ID。
已在 Flowable **8.0.0** 上测试。

## 依赖

::: code-group

```kotlin [Gradle (Kotlin)]
dependencies {
    implementation(platform("me.ahoo.cosid:cosid-bom:__COSID_VERSION__"))
    implementation("me.ahoo.cosid:cosid-spring-boot-starter")
    implementation("me.ahoo.cosid:cosid-flowable")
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
        <artifactId>cosid-flowable</artifactId>
    </dependency>
</dependencies>
```

:::

## Spring Boot 自动装配

当 `FlowableIdGenerator` 与 `org.flowable.spring.boot.EngineConfigurationConfigurer` 位于 classpath 上时，
`CosIdIntegrationsConfiguration` 会注册一个 `EngineConfigurationConfigurer<SpringProcessEngineConfiguration>` Bean，
为流程引擎配置 `FlowableIdGenerator`。

| 属性 | 默认值 | 含义 |
|---|---|---|
| `cosid.flowable.enabled` | `true` | 是否自动装配 `FlowableIdGenerator` |
| `cosid.flowable.generator-name` | 系统属性 `cosid.flowable`，否则 `default` | `FlowableIdGenerator` 使用的生成器名称 |

```yaml
cosid:
  flowable:
    enabled: true
    generator-name: workflow
```

## 编程式装配（不使用 Spring）

构建 `ProcessEngineConfiguration` 时直接传入 `CosIdRuntime`：

```java
// 读取系统属性 "cosid.flowable"，未设置时使用 "default"：
processEngineConfiguration.setIdGenerator(new FlowableIdGenerator(runtime));

// 或显式指定生成器名称：
processEngineConfiguration.setIdGenerator(new FlowableIdGenerator(runtime, "workflow"));
```

## 支持的 ID 类型与策略

Flowable 的 `IdGenerator.getNextId()` 返回 `String`。`FlowableIdGenerator` 每次调用都执行 `runtime.text(generator).get()`，
因此支持**所有 CosId 策略**：

- `snowflake`、`segment`、`custom`：经生成器的 `codec` 编码（未配置时为十进制）
- `cosid80`：经其 `PartsCodec`（`radix` 或 `friendly`）编码
- `periodic-segment`：经其 `GroupedCodec` 编码
- `uuidv7`：36 字符规范 UUID 文本

每次发号时按需查找生成器也意味着 `disabled: true` 的生成器只在实际使用时失败（D24），不会阻断流程引擎初始化。

## 注意事项

::: warning friendly 文本与夏令时
Flowable 只保存文本。使用[friendly 文本](../concepts/layout-and-codecs.md#friendly-文本与夏令时)时，请将 `zone`
设为固定偏移量：会回拨的时区可能让两个 ID 得到相同的文本，而 `snowflake` 对此只记录警告。
:::

- **字段长度限制**：Flowable 默认的 `ACT_*` ID 列为 `VARCHAR(64)`。请确保编码后的文本（含 `prefix`、`suffix`、`date-prefix`）
  长度不超过 64 个字符。
