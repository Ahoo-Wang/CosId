# JDBC

`cosid-store-jdbc`: `RangeStore` and `SlotLeaseStore` over a `javax.sql.DataSource`. It depends on `cosid-core` and
`java.sql` only; the driver and the pool are the application's choice.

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

## Supported databases (D27)

| Database | Minimum | Dialect | Store clock |
|---|---|---|---|
| MySQL | 8.4 LTS | `mysql` | `utc_timestamp(6)` |
| MariaDB | 10.11 LTS | `mariadb` | `utc_timestamp(6)` |
| PostgreSQL | 15 | `postgresql` | `clock_timestamp()` |
| SQL Server | 2019 | `sqlserver` | `sysutcdatetime()` |
| H2 | 2.x (development and tests) | `h2` | `current_timestamp` |

The dialect is detected from the connection metadata (MariaDB also behind the MySQL driver). The store clock is UTC
epoch milliseconds from the database, unaffected by session time zones; uniqueness does not depend on it.

Measured below the minimum, **not a support commitment**: MySQL 8.0, MariaDB 10.6, PostgreSQL 12–14 and SQL Server
2017 passed the TCK ([all results](index.md#supported-versions-and-measured-compatibility)).

## Configuration

```yaml
spring:
  datasource:
    url: jdbc:mysql://db:3306/app
cosid:
  stores:
    db:
      type: jdbc          # the context's DataSource (or `client: <bean>`)
      timeout: 2s         # the queryTimeout of every statement, rounded up to seconds
      options:
        initSchema: false
```

| Option | Default | Meaning |
|---|---|---|
| `url`, `username`, `password` | | a connection without a `DataSource` (through `DriverManager`, unpooled) |
| `dialect` | detected | `mysql`, `mariadb`, `postgresql`, `sqlserver`, `h2`, or a registered dialect's name |
| `initSchema` | `false` | create the missing tables at start-up, and add `cosid_namespace.slot_offset` and `cosid_slot_last_owner_key` to tables of 5.0.0-alpha.1 |
| `rangeTable`, `slotTable`, `namespaceTable` | `cosid_range`, `cosid_slot`, `cosid_namespace` | table names, optionally schema-qualified |
| `fetchPlan` | `statement` | `transaction` behind an SQL proxy or read-write splitting (4.x `fetch-plan`): a reserve updates and reads its row in one transaction instead of reading a generated key |

`StoreConfig.timeout` (positive) becomes the `queryTimeout` of every statement, rounded up to whole seconds, and also
bounds connection acquisition (`SQLTransientConnectionException` / SQL state class `08`) and compare-and-set retry loops
with `StoreTimeoutException`. The store never closes a `DataSource` it was given. In code:
`JdbcStore.of(dataSource, timeout)` or `new JdbcStore(dataSource, dialect, tables, timeout[, fetchPlan])`.

## Auto-commit and transactions

The store commits its own writes, also on a pool of `autoCommit=false` (`spring.datasource.hikari.auto-commit=false`):
`Jdbc.run` switches the connection to auto-commit before the operation, checks `getAutoCommit()` again after the work
(so a connection that joined an external transaction on its first statement fails with `JdbcStoreException` and issues
nothing), and restores `autoCommit=false` afterwards. An auto-commit pool needs no switch; only a reserve in a
transaction of the store's own (`fetchPlan=transaction`, and always on H2) turns auto-commit off and on again there.

A `LazyConnectionDataSourceProxy` may be used: if it declares `defaultAutoCommit=true` over a pool of
`autoCommit=false`, an operation that would lose its writes fails with a `JdbcStoreException`.

::: warning Use a DataSource that does not join business transactions
An id that was handed out cannot be rolled back.

- Spring's `TransactionAwareDataSourceProxy`: the Spring Boot starter gives the store the target of a top-level bean.
  Passed directly in code, or behind another wrapper that reports wrapping one (`DataSource.isWrapperFor`), it is
  refused with an `IllegalArgumentException` when the store is created.
- A JTA `DataSource` is not supported: its connection joins the transaction of the caller. When the connection refuses
  or ignores the switch to auto-commit, or shows auto-commit off after the last statement, the operation fails with a
  `JdbcStoreException` and hands out nothing. A connection that joins the transaction and goes on reporting auto-commit
  cannot be recognised: a rollback of the caller then takes back ids already issued, and they are issued again.
- Any other `DataSource` that hands out the connection of a transaction the caller has open, such as Spring's
  `SingleConnectionDataSource` shared with a transaction manager, must not be used: the switch to auto-commit commits
  the caller's transaction.

Give the store a plain `DataSource` instead (`cosid.stores.<name>.client`).
:::

## Schema {#schema}

The scripts are in the jar, at `me/ahoo/cosid/store/jdbc/schema-{mysql,mariadb,postgresql,sqlserver,h2}.sql`, ready for
the default names (PostgreSQL / H2 shown):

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

- **Never delete rows (D23):** a sealed key keeps its value. Physical clean-up of old period keys is the offline
  `cosid-migration purge`.
- **Exact key comparison:** key columns use binary collations that keep trailing spaces (`utf8mb4_0900_bin` on MySQL,
  `utf8mb4_nopad_bin` on MariaDB; PostgreSQL and H2 compare exactly by default). SQL Server uses `nvarchar` / `nchar`
  with `Latin1_General_100_BIN2` (case-sensitive), but ignores trailing spaces under any collation, so the store rejects
  any key ending with a space (`IllegalArgumentException`).
- **Upgrading from 5.0.0-alpha.1:** `cosid_slot_last_owner_key` and `cosid_namespace.slot_offset` were added after
  5.0.0-alpha.1. `initSchema: true` adds both idempotently. Without `initSchema`, missing `slot_offset` is re-detected
  while absent: slot offset `0` keeps working, while any non-zero `slotOffset` fails with an `IllegalStateException`
  printing the exact `alter table` statement to run.

## How it works

- **reserve**: one statement per reservation that also returns the new value, in one round trip. On an open key,
  MySQL / MariaDB first run `update … set next_value = last_insert_id(next_value + ?)` (2 parameters, as 4.x); only for
  a new, sealed or full key (error `1690` on BIGINT overflow) do they fall back to
  `insert … values (?, last_insert_id(? + ?)) on duplicate key update next_value = if(sealed or next_value > ?, next_value + last_insert_id(0), last_insert_id(next_value + ?))`.
  Each value is read from the statement's own OK packet (`getGeneratedKeys()`), never a separate `select last_insert_id()`;
  every branch sets `last_insert_id`, so a value left on a pooled connection is never read. PostgreSQL uses
  `on conflict … returning`, SQL Server `merge … with (holdlock) … output`, and H2 merges and reads in a transaction.
  The range is `[next − size, next)`. A sealed key updates no row (`RangeSealedException`), and past `Long.MAX_VALUE`
  the store throws `RangeExhaustedException`.
- **SQL proxies** (as 4.x): a `next_value` below `size` cannot be the one the statement wrote, and the reserve fails
  instead of handing out a range; on MySQL / MariaDB so does a reserve that returned no generated key for a key that is
  neither sealed nor full. Behind a proxy that rewrites or loses `last_insert_id`, or with read-write splitting, set
  `fetchPlan: transaction` (updates and reads the row in one transaction, one extra round trip).
- **acquire**: the first use of a namespace records `{limit, tolerance, slotOffset}` and creates its `limit` slot rows.
  Then one non-locking `union all` read returns the candidates (the owner key's rows via `(namespace, last_owner_key)`,
  the preferred slot, and the first 8 free slots) with the store clock. Each step of the slot choice is one auto-commit
  compare-and-set, `update … where namespace = ? and slot = ? and fence = ? and next_floor_ms = ? and (free by the store clock)`;
  zero rows moves on to the next candidate, picking randomly among remaining free candidates after losing the lowest
  free slot to spread contention. A new owner takes two round trips.
- **renew**: reads only the store clock (`JdbcDialect.selectNowMillis()`), then runs a compare-and-set on
  `incarnation`, `fence`, `expires_at` and `ceiling_ms` from the lease; if the row moved since (a lost renewal response,
  or MySQL / MariaDB `useAffectedRows=true` returning 0 on a no-op update), the row is read in full, a verified no-op
  returns directly, and otherwise the compare-and-set retries.
- **release**: reads the lease's row, then runs a compare-and-set on `incarnation`, `fence`, `expires_at` and
  `ceiling_ms`.

## Dialect SPI

Another database, or different SQL, is a `JdbcDialect` registered with `ServiceLoader`
(`META-INF/services/me.ahoo.cosid.store.jdbc.JdbcDialect`). Registered dialects are tried before the built-in ones and
can be named by `options.dialect`. This replaces 4.x's custom SQL settings and `server-time-sql`.

```java
public interface JdbcDialect {
    String name();
    boolean supports(DatabaseMetaData metaData) throws SQLException;
    List<String> schema(JdbcTables tables);
    String nowMillis();                         // the store clock, UTC epoch ms, as a SQL expression
    OptionalLong reserve(JdbcSession session, String key, long size, long initialOffset) throws SQLException;
    void provisionSlots(JdbcSession session, String namespace, int limit) throws SQLException;
    // defaults: selectNowMillis, firstRows, createIndex, addColumn, insertNamespaceIfAbsent,
    //           checkKey, isDuplicateKey, isRetryable, isTimeout
}
```

A dialect must pass the [store TCK](test-suite.md) on its database.
