# JDBC

`cosid-store-jdbc`：基于 `javax.sql.DataSource` 的 `RangeStore` 与 `SlotLeaseStore`。它只依赖 `cosid-core` 与
`java.sql`；驱动与连接池由应用自行选择。

::: code-group

```kotlin [Gradle (Kotlin)]
dependencies {
    implementation(platform("me.ahoo.cosid:cosid-bom:__COSID_VERSION__"))
    implementation("me.ahoo.cosid:cosid-store-jdbc")
}
```

```xml [Maven]
<dependency>
    <groupId>me.ahoo.cosid</groupId>
    <artifactId>cosid-store-jdbc</artifactId>
    <version>__COSID_VERSION__</version>
</dependency>
```

:::

## 支持的数据库（D27）

| 数据库 | 最低版本 | 方言 | 存储时钟 |
|---|---|---|---|
| MySQL | 8.4 LTS | `mysql` | `utc_timestamp(6)` |
| MariaDB | 10.11 LTS | `mariadb` | `utc_timestamp(6)` |
| PostgreSQL | 15 | `postgresql` | `clock_timestamp()` |
| SQL Server | 2019 | `sqlserver` | `sysutcdatetime()` |
| H2 | 2.x（开发与测试） | `h2` | `current_timestamp` |

方言根据连接元数据探测（使用 MySQL 驱动时也能识别 MariaDB）。存储时钟是来自数据库的 UTC 纪元毫秒，不受会话时区影响；
唯一性不依赖它。

低于最低版本的实测结果，**不承诺支持**：MySQL 8.0、MariaDB 10.6、PostgreSQL 12–14 与 SQL Server 2017
通过了 TCK（[全部结果](index.md#supported-versions-and-measured-compatibility)）。

## 配置

```yaml
spring:
  datasource:
    url: jdbc:mysql://db:3306/app
cosid:
  stores:
    db:
      type: jdbc          # 使用上下文中的 DataSource（或 `client: <bean>`）
      timeout: 2s         # 每条语句的 queryTimeout，向上取整到秒
      options:
        initSchema: false
```

| 选项 | 默认值 | 含义 |
|---|---|---|
| `url`、`username`、`password` | | 没有 `DataSource` 时的连接（通过 `DriverManager`，无连接池） |
| `dialect` | 自动探测 | `mysql`、`mariadb`、`postgresql`、`sqlserver`、`h2`，或已注册方言的名称 |
| `initSchema` | `false` | 启动时创建缺失的表，并为 5.0.0-alpha.1 的表补上 `cosid_namespace.slot_offset` 与 `cosid_slot_last_owner_key` |
| `rangeTable`、`slotTable`、`namespaceTable` | `cosid_range`、`cosid_slot`、`cosid_namespace` | 表名，可带 schema 限定 |
| `fetchPlan` | `statement` | 位于 SQL 代理或读写分离之后时设为 `transaction`（对应 4.x 的 `fetch-plan`）：reserve 在同一事务内更新并读取该行，而不读取 generated key |

`StoreConfig.timeout`（必须为正）作为每条语句的 `queryTimeout`（向上取整到整秒），同时约束取连接超时
（`SQLTransientConnectionException` / SQL 状态类 `08`）以及比较并交换的重试循环，超时时抛出
`StoreTimeoutException`。存储绝不关闭传入的 `DataSource`。代码中：
`JdbcStore.of(dataSource, timeout)` 或 `new JdbcStore(dataSource, dialect, tables, timeout[, fetchPlan])`。

## 自动提交与事务

存储自行提交自己的写入，连接池为 `autoCommit=false`（`spring.datasource.hikari.auto-commit=false`）时也是如此：
`Jdbc.run` 在操作前把连接切换为自动提交，工作结束后再次检查 `getAutoCommit()`（若连接在第一条语句才加入外部事务，
则以 `JdbcStoreException` 失败且不发出任何结果），随后恢复为 `autoCommit=false`。自动提交的连接池不需要这种切换；
只有存储在自有事务中执行 reserve 时（`fetchPlan=transaction`，以及 H2 上始终如此）才会在该事务内关闭再恢复自动提交。

可以使用 `LazyConnectionDataSourceProxy`：如果它在 `autoCommit=false` 的连接池之上声明了 `defaultAutoCommit=true`，
会导致写入丢失的操作会以 `JdbcStoreException` 失败。

::: warning 使用不参与业务事务的 DataSource
已经发出的 ID 无法回滚。

- Spring 的 `TransactionAwareDataSourceProxy`：Spring Boot starter 会把顶层 Bean 的目标数据源交给存储。
  在代码中直接传入，或它位于另一个声明自己包装了它（`DataSource.isWrapperFor`）的包装器之后时，创建存储即以
  `IllegalArgumentException` 拒绝。
- 不支持 JTA `DataSource`：它的连接会加入调用方的事务。当连接拒绝或忽略切换为自动提交，或在最后一条语句后显示自动提交已关闭时，
  操作以 `JdbcStoreException` 失败且不发出任何结果。但加入事务后仍报告自动提交的连接无法识别：
  此时调用方回滚会收回已发出的 ID，这些 ID 会被再次发出。
- 其他会交出调用方已开启事务所用连接的 `DataSource` 也不能使用，例如与事务管理器共用的 Spring
  `SingleConnectionDataSource`：切换为自动提交会提交调用方的事务。

请改为向存储提供普通的 `DataSource`（`cosid.stores.<name>.client`）。
:::

## 表结构 {#表结构}

脚本在 jar 中，位于 `me/ahoo/cosid/store/jdbc/schema-{mysql,mariadb,postgresql,sqlserver,h2}.sql`，按默认表名编写
（下面以 PostgreSQL / H2 为例）：

```sql
create table cosid_range (
    range_key   varchar(255) not null primary key,
    next_value  bigint       not null,
    sealed      boolean      not null default false
);
create table cosid_slot (
    namespace      varchar(100) not null,
    slot           integer      not null,
    owner_key      varchar(255),
    incarnation    char(36),
    last_owner_key varchar(255),
    fence          bigint       not null default 0,
    expires_at     bigint       not null default 0,
    floor_ms       bigint       not null default 0,
    ceiling_ms     bigint       not null default 0,
    next_floor_ms  bigint       not null default 0,
    primary key (namespace, slot)
);
create index cosid_slot_last_owner_key on cosid_slot (namespace, last_owner_key);
create table cosid_namespace (
    namespace    varchar(100) not null primary key,
    slot_limit   integer      not null,
    tolerance_ms bigint       not null,
    slot_offset  integer      not null default 0
);
```

- **行永不删除（D23）：** 已封存的 key 保留其值。旧周期 key 的物理清理由离线的 `cosid-migration purge` 完成。
- **精确比较 key：** key 列使用保留尾随空格的二进制排序规则（MySQL 为 `utf8mb4_0900_bin`，MariaDB 为
  `utf8mb4_nopad_bin`；PostgreSQL 与 H2 默认精确比较）。SQL Server 使用 `nvarchar` / `nchar` 配合
  `Latin1_General_100_BIN2`（区分大小写），但无论何种排序规则都会忽略尾随空格，因此存储直接拒绝以空格结尾的 key
  （`IllegalArgumentException`）。
- **从 5.0.0-alpha.1 升级：** `cosid_slot_last_owner_key` 与 `cosid_namespace.slot_offset` 在 5.0.0-alpha.1 之后新增。
  `initSchema: true` 会幂等补建两者。未启用 `initSchema` 时，缺失的 `slot_offset` 在补列前会被重复探测：
  槽位偏移量 `0` 照常工作，任何非零 `slotOffset` 则以 `IllegalStateException` 失败并打印需要执行的确切 `alter table` 语句。

## 工作原理

- **reserve**：每次预留一条返回新值的语句，一次往返。对于未封存的已有 key，MySQL / MariaDB 先执行
  `update … set next_value = last_insert_id(next_value + ?)`（2 个参数，与 4.x 相同）；仅在匹配 0 行（新 key 或已封存）
  或发生 BIGINT 溢出（错误 `1690`）时，才回退到
  `insert … values (?, last_insert_id(? + ?)) on duplicate key update next_value = if(sealed or next_value > ?, next_value + last_insert_id(0), last_insert_id(next_value + ?))`。
  新值直接从该语句自身的 OK 包（`getGeneratedKeys()`）读取，不再另发 `select last_insert_id()`；
  每个分支都会设置 `last_insert_id`，因此绝不会读到连接池连接上残留的旧值。PostgreSQL 使用
  `on conflict … returning`，SQL Server 使用 `merge … with (holdlock) … output`，H2 在一个事务内 merge 并读取。
  区间为 `[next − size, next)`。已封存的 key 不更新任何行（`RangeSealedException`），超过 `Long.MAX_VALUE`
  时存储抛出 `RangeExhaustedException`。
- **SQL 代理**（同 4.x）：小于 `size` 的 `next_value` 不可能是本语句写入的值，reserve 失败而不发出区间；
  MySQL / MariaDB 上若语句没有返回 generated key、而该 key 既未封存也未满，同样失败。位于会改写或丢失 `last_insert_id`
  的代理之后、或使用读写分离时，设置 `fetchPlan: transaction`（在同一事务内更新并读取该行，多一次往返）。
- **acquire**：命名空间首次使用时记录 `{limit, tolerance, slotOffset}` 并创建 `limit` 行槽位。
  随后一次非锁定 `union all` 读取返回候选槽位（通过 `(namespace, last_owner_key)` 索引查出的该 owner key 的行、
  preferred 槽位与前 8 个空闲槽位）及存储时钟。槽位选择的每一步是一次自动提交的比较并交换：
  `update … where namespace = ? and slot = ? and fence = ? and next_floor_ms = ? and (按存储时钟判断空闲)`；
  影响 0 行则换下一个候选，在竞争最小空闲槽位失败后会从其余空闲候选中随机选取以分散竞争。新的持有者需要两次往返。
- **renew**：先只读取存储时钟（`JdbcDialect.selectNowMillis()`），再按租约中的 `incarnation`、`fence`、`expires_at`
  与 `ceiling_ms` 做比较并交换；若该行在此期间已变动（续约响应丢失，或 MySQL / MariaDB 开启 `useAffectedRows=true`
  时无变化更新返回 0），则完整读取该行，确认无需更新时直接返回，否则重试比较并交换。
- **release**：读取租约所在行，然后对 `incarnation`、`fence`、`expires_at` 与 `ceiling_ms` 做比较并交换。

## 方言 SPI

其他数据库或不同的 SQL，通过以 `ServiceLoader` 注册的 `JdbcDialect` 实现
（`META-INF/services/me.ahoo.cosid.store.jdbc.JdbcDialect`）。已注册的方言先于内置方言尝试，
并可通过 `options.dialect` 指定名称。这取代了 4.x 的自定义 SQL 配置与 `server-time-sql`。

```java
public interface JdbcDialect {
    String name();
    boolean supports(DatabaseMetaData metaData) throws SQLException;
    List<String> schema(JdbcTables tables);
    String nowMillis();                         // 存储时钟，UTC 纪元毫秒，以 SQL 表达式表示
    OptionalLong reserve(JdbcSession session, String key, long size, long initialOffset) throws SQLException;
    void provisionSlots(JdbcSession session, String namespace, int limit) throws SQLException;
    // 默认方法：selectNowMillis、firstRows、createIndex、addColumn、insertNamespaceIfAbsent、
    //           checkKey、isDuplicateKey、isRetryable、isTimeout
}
```

方言必须在其数据库上通过[存储 TCK](test-suite.md)。
