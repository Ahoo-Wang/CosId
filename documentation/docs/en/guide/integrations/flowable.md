# Flowable

`FlowableIdGenerator` (artifact `cosid-flowable`, package `me.ahoo.cosid.flowable`) implements Flowable's
`org.flowable.common.engine.impl.cfg.IdGenerator` on top of `CosIdRuntime`, turning Flowable process, task, and
execution IDs into CosId text IDs from any configured generator. Tested with Flowable **8.0.0**.

## Dependencies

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

## Spring Boot auto-configuration

When `FlowableIdGenerator` and `org.flowable.spring.boot.EngineConfigurationConfigurer` are on the classpath,
`CosIdIntegrationsConfiguration` registers an `EngineConfigurationConfigurer<SpringProcessEngineConfiguration>` bean
that installs `FlowableIdGenerator` on the process engine configuration.

| Property | Default | Meaning |
|---|---|---|
| `cosid.flowable.enabled` | `true` | enables auto-configuration of `FlowableIdGenerator` |
| `cosid.flowable.generator-name` | system property `cosid.flowable`, else `default` | generator name used by `FlowableIdGenerator` |

```yaml
cosid:
  flowable:
    enabled: true
    generator-name: workflow
```

## Programmatic wiring (without Spring)

Pass your `CosIdRuntime` directly to `FlowableIdGenerator` when building the `ProcessEngineConfiguration`:

```java
// Uses system property "cosid.flowable", else "default":
processEngineConfiguration.setIdGenerator(new FlowableIdGenerator(runtime));

// Or explicitly choose a named generator:
processEngineConfiguration.setIdGenerator(new FlowableIdGenerator(runtime, "workflow"));
```

## Supported ID types and strategies

Flowable's `IdGenerator.getNextId()` returns `String`. `FlowableIdGenerator` calls `runtime.text(generator).get()` on
every invocation, so **every CosId strategy** works:

- `snowflake`, `segment`, `custom`: encoded through the generator's `codec` (decimal when no codec is configured)
- `cosid80`: encoded through its `PartsCodec` (`radix` or `friendly`)
- `periodic-segment`: encoded through its `GroupedCodec`
- `uuidv7`: canonical 36-character UUID text

Looking up the generator on every call also means a `disabled: true` generator fails lazily when used (D24), rather than
blocking process engine initialization.

## Caveats

::: warning Friendly text and daylight saving time
Flowable keeps only the text. With
[friendly text](../concepts/layout-and-codecs.md#friendly-text-and-daylight-saving-time), configure a fixed offset as
its `zone`: a zone that sets its clocks back can give two IDs the same text, and a `snowflake` generator only logs a
warning.
:::

- **Column length limit**: Flowable's default `ACT_*` ID columns are `VARCHAR(64)`. Keep your generator's encoded text
  (including any `prefix`, `suffix`, or `date-prefix`) within 64 characters.
