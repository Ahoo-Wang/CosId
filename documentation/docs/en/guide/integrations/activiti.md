# Activiti

`ActivitiIdGenerator` (artifact `cosid-activiti`, package `me.ahoo.cosid.activiti`) implements Activiti's
`org.activiti.engine.impl.cfg.IdGenerator` on top of `CosIdRuntime`, turning Activiti process, task, and execution IDs
into CosId text IDs from any configured generator. Tested with Activiti **7.0.0.SR1**.

## Dependencies

::: code-group

```kotlin [Gradle (Kotlin)]
dependencies {
    implementation(platform("me.ahoo.cosid:cosid-bom:__COSID_VERSION__"))
    implementation("me.ahoo.cosid:cosid-spring-boot-starter")
    implementation("me.ahoo.cosid:cosid-activiti")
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
        <artifactId>cosid-activiti</artifactId>
    </dependency>
</dependencies>
```

:::

::: tip MyBatis version pinned to 3.5.20
Activiti 7.0.0.SR1 transitively brings MyBatis 3.4.2 (vulnerable to GHSA-qq48-m4jx-xqh8, fixed in 3.5.6), while MyBatis
3.6 removes `TypeHandlerRegistry.register(Class, JdbcType, TypeHandler)` that Activiti 7 calls. `cosid-activiti`
therefore declares a direct dependency on **MyBatis 3.5.20** so both Maven and Gradle resolve the patched 3.5 release.
If your application also includes `cosid-mybatis` (built on MyBatis 3.6.0), pin MyBatis to `3.5.20` when running
Activiti 7.
:::

## Spring Boot auto-configuration

When `ActivitiIdGenerator` and `org.activiti.spring.boot.ProcessEngineConfigurationConfigurer` are on the classpath,
`CosIdIntegrationsConfiguration` registers a `ProcessEngineConfigurationConfigurer` bean that installs
`ActivitiIdGenerator` on the process engine configuration.

| Property | Default | Meaning |
|---|---|---|
| `cosid.activiti.enabled` | `true` | enables auto-configuration of `ActivitiIdGenerator` |
| `cosid.activiti.generator-name` | system property `cosid.activiti`, else `default` | generator name used by `ActivitiIdGenerator` |

```yaml
cosid:
  activiti:
    enabled: true
    generator-name: workflow
```

## Programmatic wiring (without Spring)

Pass your `CosIdRuntime` directly to `ActivitiIdGenerator` when building the `ProcessEngineConfiguration`:

```java
// Uses system property "cosid.activiti", else "default":
processEngineConfiguration.setIdGenerator(new ActivitiIdGenerator(runtime));

// Or explicitly choose a named generator:
processEngineConfiguration.setIdGenerator(new ActivitiIdGenerator(runtime, "workflow"));
```

## Supported ID types and strategies

Activiti's `IdGenerator.getNextId()` returns `String`. `ActivitiIdGenerator` calls `runtime.text(generator).get()` on
every invocation, so **every CosId strategy** works:

- `snowflake`, `segment`, `custom`: encoded through the generator's `codec` (decimal when no codec is configured)
- `cosid80`: encoded through its `PartsCodec` (`radix` or `friendly`)
- `periodic-segment`: encoded through its `GroupedCodec`
- `uuidv7`: canonical 36-character UUID text

Looking up the generator on every call also means a `disabled: true` generator fails lazily when used (D24), rather than
blocking process engine initialization.

## Caveats

::: warning Friendly text and daylight saving time
Activiti keeps only the text. With
[friendly text](../concepts/layout-and-codecs.md#friendly-text-and-daylight-saving-time), configure a fixed offset as
its `zone`: a zone that sets its clocks back can give two IDs the same text, and a `snowflake` generator only logs a
warning.
:::

- **Column length limit**: Activiti's default `ACT_*` ID columns are `VARCHAR(64)`. Keep your generator's encoded text
  (including any `prefix`, `suffix`, or `date-prefix`) within 64 characters.
