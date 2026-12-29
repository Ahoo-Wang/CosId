# Spring Boot Starter

`cosid-spring-boot-starter` is the only starter (D14). It brings `cosid-core`, `cosid-spring-boot-autoconfigure`, and
`spring-boot-starter`, and nothing else; add the store and integration artifacts you use. It targets **Java 21+** and **Spring Boot 4.2.1+** (per D49, the build's Boot is the minimum supported and its
resolved versions are written to the published metadata; 5.0.0–5.1.1 required 4.1.2+, and 4.0.x is not supported),
tested on Java 21 and 25.

::: code-group

```kotlin [Gradle (Kotlin)]
dependencies {
    implementation(platform("me.ahoo.cosid:cosid-bom:__COSID_VERSION__"))
    implementation("me.ahoo.cosid:cosid-spring-boot-starter")
    implementation("me.ahoo.cosid:cosid-store-redis") // or -jdbc, -mongo, -zookeeper, -remote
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
        <artifactId>cosid-store-redis</artifactId>
    </dependency>
</dependencies>
```

:::

## One configuration model

Stores are declared once and referenced by name, generators of different strategies can use different stores, and
generators, stores and machines have no `enabled` switches: what is used follows from what is declared (a generator is
switched off with `disabled: true`). The master switch is `cosid.enabled` (default `true`); the integrations keep
switches of their own (`cosid.mybatis.enabled`, `cosid.jdbc.enabled`, `cosid.activiti.enabled`,
`cosid.flowable.enabled`, see the [configuration reference](../../reference/config/basic.md)).

An unknown `cosid.*` key in configuration files or command-line arguments fails startup so a typo never falls back to a
default silently (`cosid.stores.<name>.options.*`, integration keys, server keys, system properties and environment
variables are excluded from that check).

```yaml
cosid:
  namespace: shop
  stores:
    db:    { type: jdbc, timeout: 2s }
    cache: { type: redis, timeout: 1s, options: { uri: "redis://redis:6379", wait: auto } }
  machine:
    leased:
      store: cache
      bits: 10
      ttl: 30s
      tolerance: 1s
      preferred-slot: ${POD_ORDINAL:}
  generators:
    default:
      strategy: snowflake
      codec: [ { radix: { radix: 62, width: 11, pad-start: true } } ]
    order:
      strategy: segment
      store: db
      codec: [ { radix: { radix: 62 } }, { prefix: "O" } ]
    trace:
      strategy: snowflake
      codec: [ { friendly: { zone: "+08:00" } } ]
    bill:
      strategy: periodic-segment
      store: db
      period: YEAR_MONTH_DAY
      zone: Asia/Shanghai
      codec: [ { date-prefix: { delimiter: "" } }, { radix: { radix: 10, width: 6, pad-start: true } } ]
    token:
      strategy: cosid80
      codec: [ { radix: { radix: 62 } } ]
    legacy:
      strategy: segment
      store: db
      disabled: true          # declared, not created: its bean throws GeneratorDisabledException
  metrics:
    generated:
      enabled: false
```

Every property and default: [configuration reference](../../reference/config/basic.md).

## Beans

| Bean | Type |
|---|---|
| `cosIdRuntimeSpec` | `RuntimeSpec` (bound from `cosid.*` and customized by `RuntimeSpecCustomizer` beans) |
| `cosIdRuntime` | `CosIdRuntime`, closed with the context after generator beans and before store clients |
| one per generator, **named after it** | `IdGenerator` (`snowflake`, `segment`, `custom`; `default` is `@Primary`), `PartsIdGenerator` (`cosid80`), `GroupedIdGenerator` (`periodic-segment`), `UuidV7Generator` (`uuidv7`, the concrete class) |
| `cosIdFiller` | `IdFiller` (`runtime.filler()`) |

If a generator's name is already taken by another bean or alias in the context, startup fails rather than silently
overriding that bean.

```java
public OrderService(IdGenerator ids,                                  // "default"
                    @Qualifier("order") IdGenerator orderIds,
                    @Qualifier("bill") GroupedIdGenerator billNos,
                    CosIdRuntime runtime) { ... }
```

Text views come from the runtime: `runtime.text(name)` works uniformly for every strategy, `runtime.stringGenerator("order")`
returns a `StringIdGenerator` for `long` strategies, `runtime.get("token", PartsCodec.class)` and
`runtime.get("bill", GroupedCodec.class)` return the codecs, and `runtime.get(name, TimeBasedGenerator.class)` or
`SegmentGenerator.class` return the concrete generators.

## Store clients

A store uses the bean named by `cosid.stores.<name>.client`; otherwise the single (or `@Primary`) bean of its type's
client in this context or an ancestor context: a `DataSource` for `jdbc` (`TransactionAwareDataSourceProxy` is
automatically unwrapped so CosId commits its own writes outside caller transactions); a Lettuce `AbstractRedisClient`
(`RedisClient` / `RedisClusterClient`) or Spring Data's `RedisConnectionFactory` for `redis` (through
`SpringDataRedisScripts`); a `MongoClient` for `mongo`; a `CuratorFramework` for `zookeeper`. Only stores referenced by
an enabled generator or started machine look up a client bean. Without one, the store connects from its options.
`StoreProvider` beans add store types of your own, and a `HostResolver` bean (auto-configured from Spring Cloud's
`InetUtils` when present) supplies the host part of the default owner key.

## Changing generators in code

```java
@Bean
static RuntimeSpecCustomizer moreGenerators() {          // static: it runs while bean definitions are processed
    return spec -> spec.toBuilder()
        .generator("audit", GeneratorSpec.Segment.builder("db").build())
        .build();
}
```

Customizers run in `@Order` before the runtime starts, and the generators they add get beans too. A customizer must
not depend on other beans (it is a `static @Bean`), as in 4.x.

An `IdGenerator` of your own joins the runtime by its bean name (4.x `IdGeneratorProvider.set`):

```yaml
cosid:
  generators:
    legacy: { strategy: custom, ref: legacyIdGenerator, codec: [ { radix: { radix: 62 } } ] }
```

The runtime serves it like the others (bean, `IdFiller`, endpoint) but does not close it, and the bean must not depend
on `CosIdRuntime`. In code, `GeneratorSpec.Instance.builder(ids).build()` takes the instance itself.

## Actuator, metrics, health, and native images

- **Endpoint `cosid`**: `GET /actuator/cosid` describes every generator, `/actuator/cosid/{name}` one, and
  `/actuator/cosid/{name}/long` or `/string` generates one id (`404` for an unknown generator; `400` for a disabled one
  or `/long` on a text-only strategy). It is read-only (D17); the 4.x delete operation became the `disabled` property.
- **Health `cosid`** (`/actuator/health/cosid`, switch `management.health.cosid.enabled`, default `true`): reports the
  status of every started machine slot.
- **Micrometer**: 19 `cosid.*` meters via `CosIdMeterListener` when a `MeterRegistry` is present. See
  [metrics and health](../operations/monitoring.md).
- **Integrations**: Jackson, MyBatis, Spring Data JDBC, Activiti, Flowable, and Axon set themselves up via
  `CosIdIntegrationsConfiguration` when their library and the matching CosId artifact (`cosid-jackson`,
  `cosid-mybatis`, …) are on the classpath (note that `cosid.jdbc.enabled` is `false` by default).
- **AOT & GraalVM Native Image**: `CosIdRuntimeHints` registers the reflection and resource hints the runtime needs
  (store providers, JDBC dialects and schemas, Redis Lua scripts, Axon `IdentifierFactory`, `GeneratorBean`,
  `CosIdEndpoint.Generator`, `CosIdProperties` records, and `LettuceConnectionFactory`). `CosIdGeneratorRegistrar`
  sets the generic target type (`GeneratorBean<T>`) on every generator bean definition so AOT-generated definitions
  preserve each generator's exact bean type (`IdGenerator`, `PartsIdGenerator`, `GroupedIdGenerator`,
  `UuidV7Generator`). Under AOT (a native image or `spring.aot.enabled`), **the set of generator beans is fixed at
  build time**: the runtime still binds `cosid.*` at startup so existing generators' settings may change at deploy time,
  but a generator added at deploy time has no bean (use `CosIdRuntime.generator(name)`), and the bean of one removed
  then fails when used. Add or remove generators in the configuration visible at build time.

Each Spring context gets its own runtime (4.x's `provider.isolated` is the default and only mode).
