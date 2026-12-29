# MyBatis

`CosIdInterceptor`（artifact `cosid-mybatis`，包 `me.ahoo.cosid.mybatis`）是一个 MyBatis `Interceptor`，在每条 `INSERT`
语句执行前填充实体的 `@CosId` 字段。对于以 `listKey`（默认 `list`）传入的批量集合，它也会逐个填充其中的非空实体。
基于 MyBatis **3.6.0** 构建与测试。

## 依赖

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

## Spring Boot 自动装配

当 `cosid-mybatis` 与 MyBatis（`org.apache.ibatis.plugin.Interceptor`）均位于 classpath 上时，
`CosIdIntegrationsConfiguration` 会注册一个 `CosIdInterceptor` Bean（受 `@ConditionalOnMissingBean` 与 `cosid.enabled=true` 控制）。

| 属性 | 默认值 | 含义 |
|---|---|---|
| `cosid.mybatis.enabled` | `true` | 是否注册 `CosIdInterceptor` Bean |
| `cosid.mybatis.list-key` | `list` | 批量插入时参数 Map 中存放实体 `Iterable` 的 key |

```yaml
cosid:
  mybatis:
    enabled: true
    list-key: list
```

## 用法与参数规则

在实体上标注 `@CosId`（见 [@CosId 字段填充](annotation.md)）：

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

`CosIdInterceptor` 拦截 `SqlCommandType == INSERT` 的 `Executor.update(MappedStatement, Object)`，与 4.x 一致只填充两种参数：

| INSERT 的参数 | 是否填充 |
|---|---|
| 实体本身：`insert(Order order)` | 是 |
| MyBatis 参数 Map 中 `listKey` 下的 `Iterable`：`insertAll(List<Order> orders)`、`insertAll(@Param("list") List<Order> orders)` | 逐个填充非空实体 |
| 参数 Map 中的其他值：`insert(@Param("order") Order order)`、以其他 key 传入的集合 | 否 |

单个实体请不要加 `@Param`，批量插入请使用配置的 `listKey`。

## 编程式装配（不使用 Spring）

将 `runtime.filler()` 传入 `CosIdInterceptor` 并注册到 MyBatis 的 `Configuration`：

```java
Configuration configuration = sqlSessionFactory.getConfiguration();
configuration.addInterceptor(new CosIdInterceptor(runtime.filler()));          // 默认 listKey 为 "list"
// 或指定自定义的批量参数 key：
configuration.addInterceptor(new CosIdInterceptor(runtime.filler(), "items"));
```

## 支持的类型与注意事项

- **支持的字段类型**：`CosIdInterceptor` 委托给 [`IdFiller`](annotation.md#支持的字段类型与未设置判定)，支持 `long`/`Long`、
  `int`/`Integer`、`String`（经 `runtime.text(name)` 编码）以及 `java.util.UUID`（搭配 `uuidv7` 生成器）。已有非空或正数 ID 不会被覆盖。
- **`String` 字段中的 friendly 文本**：在 `String` 字段中使用 friendly 文本时请设置固定偏移量 `zone`
  （[原因](../concepts/layout-and-codecs.md#friendly-文本与夏令时)）。
- **反射与 GraalVM 原生镜像**：`IdFiller` 首次使用时通过反射解析实体字段/getter/setter；编译原生镜像时需为实体类注册反射提示
  （见[注解注意事项](annotation.md#访问器解析与注意事项)）。
- **与 Activiti 7 共存**：`cosid-mybatis` 基于 MyBatis 3.6.0 构建，而 Activiti 7 需要 MyBatis 3.5.x
  （见 [Activiti](activiti.md#依赖)）。
