# Spring Boot Starter

`cosid-spring-boot-starter` 是唯一的 starter（D14）。它只引入 `cosid-core`、`cosid-spring-boot-autoconfigure` 与
`spring-boot-starter`，不引入其他依赖；用到哪些存储或集成就自行添加对应的 artifact。它要求 **Java 21+** 与 **Spring Boot 4.2.1+**（按 D49，构建所用 Boot 即最低支持版本，发布元数据写入其解析出的版本；5.0.0–5.1.1 为 4.1.2+，不支持 4.0.x），并在 Java 21 与 25 上完成测试。

::: code-group

```kotlin [Gradle (Kotlin)]
dependencies {
    implementation(platform("me.ahoo.cosid:cosid-bom:__COSID_VERSION__"))
    implementation("me.ahoo.cosid:cosid-spring-boot-starter")
    implementation("me.ahoo.cosid:cosid-store-redis") // 或 -jdbc、-mongo、-zookeeper、-remote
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

## 统一的配置模型

存储只声明一次、按名称引用，不同策略的生成器可以使用不同的存储；生成器、存储与 machine 没有 `enabled` 开关：用到什么由声明了什么决定
（关闭某个生成器用 `disabled: true`）。总开关是 `cosid.enabled`（默认 `true`）；各集成保留自己的开关（`cosid.mybatis.enabled`、
`cosid.jdbc.enabled`、`cosid.activiti.enabled`、`cosid.flowable.enabled`，见[配置参考](../../reference/config/basic.md)）。

配置文件或命令行参数中绑定不到任何字段的 `cosid.*` 键会让启动失败，避免拼错的键悄悄退回默认值（`cosid.stores.<name>.options.*`、
集成与 server 的键，以及系统属性和环境变量除外）。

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
      disabled: true          # 已声明但不创建：其 Bean 抛出 GeneratorDisabledException
  metrics:
    generated:
      enabled: false
```

全部属性与默认值见[配置参考](../../reference/config/basic.md)。

## Bean

| Bean | 类型 |
|---|---|
| `cosIdRuntimeSpec` | `RuntimeSpec`（由 `cosid.*` 绑定并经 `RuntimeSpecCustomizer` Bean 定制） |
| `cosIdRuntime` | `CosIdRuntime`，随上下文关闭，且在生成器 Bean 之后、存储客户端之前关闭 |
| 每个生成器一个，**以生成器名命名** | `IdGenerator`（`snowflake`、`segment`、`custom`；`default` 为 `@Primary`）、`PartsIdGenerator`（`cosid80`）、`GroupedIdGenerator`（`periodic-segment`）、`UuidV7Generator`（`uuidv7`，具体类） |
| `cosIdFiller` | `IdFiller`（`runtime.filler()`） |

如果生成器名称已被上下文中的其他 Bean 或别名占用，启动会直接失败，不会静默覆盖原有 Bean。

```java
public OrderService(IdGenerator ids,                                  // "default"
                    @Qualifier("order") IdGenerator orderIds,
                    @Qualifier("bill") GroupedIdGenerator billNos,
                    CosIdRuntime runtime) { ... }
```

文本视图从运行时获取：`runtime.text(name)` 统一支持所有策略，`runtime.stringGenerator("order")` 为 `long` 策略返回
`StringIdGenerator`，`runtime.get("token", PartsCodec.class)` 与 `runtime.get("bill", GroupedCodec.class)` 返回编解码器，
`runtime.get(name, TimeBasedGenerator.class)` 或 `SegmentGenerator.class` 返回具体生成器。

## 存储客户端

存储使用 `cosid.stores.<name>.client` 指定名称的 Bean；未指定时使用当前上下文或父上下文中该类型客户端的唯一（或 `@Primary`）Bean：
`jdbc` 为 `DataSource`（会自动解包 `TransactionAwareDataSourceProxy`，使 CosId 在调用方事务之外提交自己的写入）；`redis` 为 Lettuce 的
`AbstractRedisClient`（`RedisClient` / `RedisClusterClient`）或 Spring Data 的 `RedisConnectionFactory`（经由 `SpringDataRedisScripts`）；
`mongo` 为 `MongoClient`；`zookeeper` 为 `CuratorFramework`。只有被已启用生成器或已启动 machine 引用的存储才会查找客户端 Bean。
没有客户端 Bean 时，存储按其 options 自行建立连接。`StoreProvider` Bean 可添加自定义存储类型，`HostResolver` Bean（存在 Spring Cloud 的
`InetUtils` 时自动装配）提供默认 owner key 的主机部分。

## 在代码中修改生成器

```java
@Bean
static RuntimeSpecCustomizer moreGenerators() {          // static：它在处理 Bean 定义期间运行
    return spec -> spec.toBuilder()
        .generator("audit", GeneratorSpec.Segment.builder("db").build())
        .build();
}
```

Customizer 在运行时启动前按 `@Order` 依次执行，它们添加的生成器同样会注册 Bean。Customizer 不能依赖其他 Bean
（它是 `static @Bean`），与 4.x 相同。

自己的 `IdGenerator` 按 Bean 名加入运行时（对应 4.x 的 `IdGeneratorProvider.set`）：

```yaml
cosid:
  generators:
    legacy: { strategy: custom, ref: legacyIdGenerator, codec: [ { radix: { radix: 62 } } ] }
```

运行时像其他生成器一样提供它（Bean、`IdFiller`、端点），但不负责关闭；该 Bean 不能依赖 `CosIdRuntime`。
代码中可用 `GeneratorSpec.Instance.builder(ids).build()` 直接传入实例。

## Actuator、指标、健康检查与原生镜像

- **端点 `cosid`**：`GET /actuator/cosid` 描述所有生成器，`/actuator/cosid/{name}` 描述单个生成器，
  `/actuator/cosid/{name}/long` 或 `/string` 生成一个 ID（未知生成器返回 `404`；已禁用或对纯文本策略调用 `/long` 返回 `400`）。
  端点只读（D17）；4.x 的删除操作改为 `disabled` 属性。
- **健康检查 `cosid`**（`/actuator/health/cosid`，开关 `management.health.cosid.enabled`，默认 `true`）：报告每个已启动机器号槽位的状态。
- **Micrometer**：存在 `MeterRegistry` 时通过 `CosIdMeterListener` 注册 19 个 `cosid.*` 指标。见[指标与健康检查](../operations/monitoring.md)。
- **集成**：Jackson、MyBatis、Spring Data JDBC、Activiti、Flowable 与 Axon 在其库与对应的 CosId artifact（`cosid-jackson`、
  `cosid-mybatis`……）位于 classpath 上时通过 `CosIdIntegrationsConfiguration` 自动装配（注意 `cosid.jdbc.enabled` 默认为 `false`）。
- **AOT 与 GraalVM 原生镜像**：`CosIdRuntimeHints` 注册运行时所需的反射与资源提示（存储提供者、JDBC 方言与 schema、Redis Lua 脚本、
  Axon `IdentifierFactory`、`GeneratorBean`、`CosIdEndpoint.Generator`、`CosIdProperties` record 以及 `LettuceConnectionFactory`）。
  `CosIdGeneratorRegistrar` 为每个生成器 Bean 定义设置泛型目标类型（`GeneratorBean<T>`），使 AOT 生成的定义在运行期保留各自的精确 Bean 类型
  （`IdGenerator`、`PartsIdGenerator`、`GroupedIdGenerator`、`UuidV7Generator`）。在 AOT 下（native image 或 `spring.aot.enabled`），
  **生成器 Bean 的集合在构建期固定**：运行时启动时仍会绑定 `cosid.*`，因此部署期可以修改已有生成器的参数，但部署期新增的生成器没有 Bean
  （改用 `CosIdRuntime.generator(name)` 获取），部署期删掉的生成器其 Bean 在使用时失败。增删生成器需修改构建期可见的配置。

每个 Spring 上下文拥有自己的运行时（4.x 的 `provider.isolated` 是默认且唯一的模式）。
