# Axon

`CosIdIdentifierFactory`（artifact `cosid-axon`，包 `me.ahoo.cosid.axon`）实现 Axon Framework 4 的
`org.axonframework.common.IdentifierFactory`，为 Axon 的命令、事件与 Saga 提供 CosId 文本 ID。已在 Axon **4.13.2** 上测试。

Axon 5 已移除 `IdentifierFactory`；本模块仅适用于 Axon 4。

## 依赖

::: code-group

```kotlin [Gradle (Kotlin)]
dependencies {
    implementation(platform("me.ahoo.cosid:cosid-bom:__COSID_VERSION__"))
    implementation("me.ahoo.cosid:cosid-spring-boot-starter")
    implementation("me.ahoo.cosid:cosid-axon")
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
        <artifactId>cosid-axon</artifactId>
    </dependency>
</dependencies>
```

:::

## Spring Boot 自动装配

`cosid-axon` 通过 `META-INF/services/org.axonframework.common.IdentifierFactory` 注册 `CosIdIdentifierFactory`
（`CosIdRuntimeHints` 也已为其注册 GraalVM 原生镜像提示）。当 `cosid-axon` 与 Axon 的 `IdentifierFactory` 位于 classpath 上时，
`CosIdIntegrationsConfiguration` 会注册一个 `DestructionAwareBeanPostProcessor`（`AxonBinder`），在 `CosIdRuntime` Bean
启动后立即绑定它，并在关闭前立即解除绑定。

| 属性 | 默认值 | 含义 |
|---|---|---|
| `cosid.axon.generator-name` | 系统属性 `cosid.axon`，否则 `default` | `CosIdIdentifierFactory` 绑定的生成器名称 |

没有 `cosid.axon.enabled` 开关：只要 `cosid-axon` 位于 classpath 上就会触发 Axon 的 `ServiceLoader` 加载。
若设置了 `cosid.enabled=false`，不会绑定运行时，调用 `IdentifierFactory.getInstance().generateIdentifier()` 会抛出 `IllegalStateException`。

```yaml
cosid:
  axon:
    generator-name: event
```

## 编程式装配（不使用 Spring）

使用 `try`-with-resources 绑定已启动的 `CosIdRuntime`，确保绑定一定被清理：

```java
try (CosIdRuntime runtime = CosIdRuntime.start(spec, options);
     CosIdIdentifierFactory.Binding binding = CosIdIdentifierFactory.bind(runtime, "event")) {
    String id = IdentifierFactory.getInstance().generateIdentifier();
}
```

生成器名传入 `null` 时回退到系统属性 `cosid.axon`，未设置则用 `"default"`。也可以显式调用 `CosIdIdentifierFactory.unbind(binding)`。

在 Axon 允许传入自定义 `IdentifierFactory` 实例的地方，可直接绕过静态绑定栈：

```java
IdentifierFactory factory = new CosIdIdentifierFactory(runtime, "event");
```

## 支持的 ID 类型与策略

`IdentifierFactory.generateIdentifier()` 返回 `String`。`CosIdIdentifierFactory` 每次调用都执行 `runtime.text(generator).get()`，
因此支持**所有 CosId 策略**（`snowflake`、`cosid80`、`segment`、`periodic-segment`、`custom` 与 `uuidv7`），
且 `disabled: true` 的生成器仅在实际调用时失败（D24）。

## 生命周期注意事项

::: warning 静态绑定栈——CosId 5 中唯一的静态状态
Axon 通过 `ServiceLoader` 将 `IdentifierFactory` 一次性加载到 JVM 级静态变量中，无法向构造函数传入 `CosIdRuntime`。
因此 `CosIdIdentifierFactory` 维护一个 JVM 级 LIFO 的 `Binding` 栈：

- **最近绑定优先**：`CosIdIdentifierFactory.bind(runtime, generator)` 将绑定压入栈顶；最近绑定的运行时服务
  `IdentifierFactory.getInstance()`。
- **精确解绑**：`binding.close()` / `CosIdIdentifierFactory.unbind(binding)` 按对象身份只移除该绑定本身，
  因此关闭多个 Spring 上下文中的一个时，其他上下文仍保持绑定。
- **多运行时场景**：同时绑定多个不同的 `CosIdRuntime` 会记录一次警告。在同一 JVM 中运行多个独立运行时时，
  请在 Axon 支持的地方直接传入 `new CosIdIdentifierFactory(runtime, generator)`。
- **未绑定报错**：没有任何活动绑定时调用 `generateIdentifier()` 会抛出 `IllegalStateException`（与 4.x 一致）。
- **测试清理**：任何调用 `CosIdIdentifierFactory.bind(...)` 的测试都**必须**关闭或解绑（使用 `try`-with-resources 或
  `@AfterEach`），以免绑定泄漏到后续测试。
:::

::: warning friendly 文本与夏令时
Axon 只保存文本。使用[friendly 文本](../concepts/layout-and-codecs.md#friendly-文本与夏令时)时，请将 `zone`
设为固定偏移量：会回拨的时区可能让两个 ID 得到相同的文本，而 `snowflake` 对此只记录警告。
:::
