# Axon

`CosIdIdentifierFactory` (artifact `cosid-axon`, package `me.ahoo.cosid.axon`) implements Axon Framework 4's
`org.axonframework.common.IdentifierFactory`, supplying CosId text IDs for Axon commands, events, and sagas. Tested
with Axon **4.13.2**.

Axon 5 removed `IdentifierFactory`; this module serves Axon 4 only.

## Dependencies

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

## Spring Boot auto-configuration

`cosid-axon` registers `CosIdIdentifierFactory` via `META-INF/services/org.axonframework.common.IdentifierFactory`
(also registered in `CosIdRuntimeHints` for GraalVM Native Image). When `cosid-axon` and Axon's `IdentifierFactory`
are on the classpath, `CosIdIntegrationsConfiguration` registers a `DestructionAwareBeanPostProcessor` (`AxonBinder`)
that binds the `CosIdRuntime` bean right after it starts and unbinds it right before it closes.

| Property | Default | Meaning |
|---|---|---|
| `cosid.axon.generator-name` | system property `cosid.axon`, else `default` | generator name bound for `CosIdIdentifierFactory` |

There is no `cosid.axon.enabled` toggle: placing `cosid-axon` on the classpath activates Axon's `ServiceLoader`
discovery. If `cosid.enabled=false`, no runtime is bound and invoking `IdentifierFactory.getInstance().generateIdentifier()`
throws `IllegalStateException`.

```yaml
cosid:
  axon:
    generator-name: event
```

## Programmatic wiring (without Spring)

Bind a started `CosIdRuntime` using `try`-with-resources so the binding is always cleaned up:

```java
try (CosIdRuntime runtime = CosIdRuntime.start(spec, options);
     CosIdIdentifierFactory.Binding binding = CosIdIdentifierFactory.bind(runtime, "event")) {
    String id = IdentifierFactory.getInstance().generateIdentifier();
}
```

Pass `null` as the generator name to fall back to system property `cosid.axon`, else `"default"`. You can also call
`CosIdIdentifierFactory.unbind(binding)` explicitly.

Where Axon accepts an explicit `IdentifierFactory` instance, you can bypass the static binding stack altogether:

```java
IdentifierFactory factory = new CosIdIdentifierFactory(runtime, "event");
```

## Supported ID types and strategies

`IdentifierFactory.generateIdentifier()` returns `String`. `CosIdIdentifierFactory` looks up `runtime.text(generator).get()`
on every call, so **every CosId strategy** works (`snowflake`, `cosid80`, `segment`, `periodic-segment`, `custom`, and
`uuidv7`), and a `disabled: true` generator fails lazily when invoked (D24).

## Lifecycle caveats

::: warning Static binding stack — the only static state in CosId 5
Axon loads its `IdentifierFactory` once via `ServiceLoader` into a JVM-wide static, so Axon cannot pass a
`CosIdRuntime` to its constructor. `CosIdIdentifierFactory` therefore maintains a JVM-wide LIFO stack of `Binding`
objects:

- **Most recent wins**: `CosIdIdentifierFactory.bind(runtime, generator)` pushes onto the front of the stack; the most
  recently bound runtime serves `IdentifierFactory.getInstance()`.
- **Safe unbinding**: `binding.close()` / `CosIdIdentifierFactory.unbind(binding)` removes that exact binding by
  identity, so closing one of several Spring contexts leaves the remaining contexts bound.
- **Multiple runtimes**: binding more than one distinct `CosIdRuntime` simultaneously logs a warning once. When running
  multiple independent runtimes in one JVM, pass `new CosIdIdentifierFactory(runtime, generator)` directly where Axon
  allows it.
- **Unbound failure**: calling `generateIdentifier()` with no active binding throws `IllegalStateException` (matching
  4.x).
- **Tests**: any test that calls `CosIdIdentifierFactory.bind(...)` **must** close or unbind it (via `try`-with-resources
  or `@AfterEach`) so it does not leak across tests.
:::

::: warning Friendly text and daylight saving time
Axon keeps only the text. With
[friendly text](../concepts/layout-and-codecs.md#friendly-text-and-daylight-saving-time), configure a fixed offset as
its `zone`: a zone that sets its clocks back can give two IDs the same text, and a `snowflake` generator only logs a
warning.
:::
