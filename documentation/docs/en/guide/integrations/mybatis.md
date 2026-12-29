# MyBatis

`CosIdInterceptor` (artifact `cosid-mybatis`, package `me.ahoo.cosid.mybatis`) is a MyBatis `Interceptor` that fills
the `@CosId` field of an entity before every `INSERT` statement. It also fills each non-null entity of a batch
collection passed under `listKey` (default `list`). Built and tested on MyBatis **3.6.0**.

## Dependencies

::: code-group

```kotlin [Gradle (Kotlin)]
dependencies {
    implementation(platform("me.ahoo.cosid:cosid-bom:__COSID_VERSION__"))
    implementation("me.ahoo.cosid:cosid-spring-boot-starter")
    implementation("me.ahoo.cosid:cosid-mybatis")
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
        <artifactId>cosid-mybatis</artifactId>
    </dependency>
</dependencies>
```

:::

## Spring Boot auto-configuration

When both `cosid-mybatis` and MyBatis (`org.apache.ibatis.plugin.Interceptor`) are on the classpath,
`CosIdIntegrationsConfiguration` registers a `CosIdInterceptor` bean (conditional on `@ConditionalOnMissingBean` and
`cosid.enabled=true`).

| Property | Default | Meaning |
|---|---|---|
| `cosid.mybatis.enabled` | `true` | registers the `CosIdInterceptor` bean |
| `cosid.mybatis.list-key` | `list` | parameter map key whose `Iterable` elements are filled on batch inserts |

```yaml
cosid:
  mybatis:
    enabled: true
    list-key: list
```

## Usage and parameter rules

Annotate your entity with `@CosId` (see [@CosId field filling](annotation.md)):

```java
public class Order {
    @CosId("order")
    private long id;
    private String item;
}
```

```xml
<insert id="insert">
    insert into t_order (id, item) values (#{id}, #{item})
</insert>

<insert id="insertAll">
    insert into t_order (id, item) values
    <foreach collection="list" item="order" separator=",">(#{order.id}, #{order.item})</foreach>
</insert>
```

`CosIdInterceptor` intercepts `Executor.update(MappedStatement, Object)` when `SqlCommandType == INSERT` and fills only
two kinds of parameter, matching 4.x:

| The INSERT's parameter | Filled |
|---|---|
| the entity itself: `insert(Order order)` | yes |
| the `Iterable` under `listKey` in MyBatis' parameter map: `insertAll(List<Order> orders)`, `insertAll(@Param("list") List<Order> orders)` | each non-null entity |
| anything else in the parameter map: `insert(@Param("order") Order order)`, a collection under another key | no |

Pass a single entity without `@Param`, and pass a batch collection under the configured `listKey`.

## Programmatic wiring (without Spring)

Add the interceptor directly to MyBatis' `Configuration`, passing `runtime.filler()`:

```java
Configuration configuration = sqlSessionFactory.getConfiguration();
configuration.addInterceptor(new CosIdInterceptor(runtime.filler()));          // default listKey "list"
// or with a custom batch parameter key:
configuration.addInterceptor(new CosIdInterceptor(runtime.filler(), "items"));
```

## Supported types and caveats

- **Supported field types**: `CosIdInterceptor` delegates to [`IdFiller`](annotation.md#supported-field-types-and-unset-semantics),
  supporting `long`/`Long`, `int`/`Integer`, `String` (encoded via `runtime.text(name)`), and `java.util.UUID` (with a
  `uuidv7` generator). Existing non-empty / positive IDs are never overwritten.
- **Friendly text in `String` fields**: set a fixed offset for `zone` when using friendly text in a `String` field
  ([why](../concepts/layout-and-codecs.md#friendly-text-and-daylight-saving-time)).
- **Reflection & GraalVM Native Image**: `IdFiller` resolves entity fields/getters/setters via reflection on first use;
  register reflection hints for entity classes when compiling a native image (see [annotation caveats](annotation.md#accessor-resolution-and-caveats)).
- **Coexistence with Activiti 7**: `cosid-mybatis` is built on MyBatis 3.6.0, whereas Activiti 7 requires MyBatis 3.5.x
  (see [Activiti](activiti.md#dependencies)).
