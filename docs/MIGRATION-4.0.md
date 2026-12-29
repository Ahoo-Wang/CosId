# Migrating from 3.x to 4.0

> [!WARNING]
> **Historical 3.x → 4.0 archive.** The `main` branch is now **CosId 5.x** (clean-room 5.0 rewrite); 4.x maintenance lives on branch `4.x`.
> If you are upgrading from 4.x to **CosId 5.x**, see the [4.x → 5.0 migration guide](../documentation/docs/en/guide/migration/from-4x.md) and [`docs/architecture/roadmap.md`](architecture/roadmap.md).

> Upgrade to the latest 3.4.x first and clear its deprecation warnings. Rolling upgrades are supported from 3.4.x only.

## Requirements

- Java 17 or later.
- Spring Boot 4.x.

## Rolling upgrade

3.4.x and 4.0 instances can share a namespace during the upgrade: 4.0 reads and writes both lease formats. Finish the upgrade before removing 3.x instances, and keep host clocks in sync with the store.

- **Same safe guard everywhere**: all instances of a namespace must use the same `cosid.machine.guarder.safe-guard-duration`. An instance with a shorter one can take over a lease that its holder still considers valid, and both then generate the same ids.
- **JDBC**: run the `ALTER TABLE` for the new lease columns before starting 4.0 instances; 4.0 fails at startup and prints the statement when the columns are missing. 4.0 also fails at startup when the `stable` column is missing, where 3.4 only logged a WARN. The statements, as `JdbcMachineLeaseStore` and `PostgreSqlDialect` print them:

  ```sql
  -- MySQL / MariaDB
  alter table cosid_machine add column stable tinyint not null default 0; -- only tables created before 3.3
  alter table cosid_machine add column renew_time bigint unsigned not null default 0, add column watermark bigint unsigned not null default 0, add column lease_version bigint unsigned not null default 0;
  -- PostgreSQL
  alter table cosid_machine add column if not exists stable smallint not null default 0;
  alter table cosid_machine add column if not exists renew_time bigint not null default 0, add column if not exists watermark bigint not null default 0, add column if not exists lease_version bigint not null default 0;
  ```
- **Proxy**: set `cosid.proxy.token` on the 3.4.x clients first (3.4 sends it, and a server without tokens ignores it), then upgrade the servers with the same token in `cosid.proxy.server.auth.tokens`, then the clients: a 4.0 server without a matching token answers 3.4 clients `401`. A server only lets clients take over a lease renewed at least `cosid.proxy.server.min-safe-guard-duration` ago (default 5 minutes, the clients' default safe guard); 4.0 clients sending a later cut-off get a 400; a shorter guard from a 3.x client (v1) is raised to the minimum with a warning. Lower it if your clients use a shorter `cosid.machine.guarder.safe-guard-duration`. With the 4.0 starter, `cosid.proxy.read-timeout` must be positive. 4.0 servers keep the v1 machine API for 3.x clients (deprecated, now stateless on the backend lease store), and 4.0 clients use the v2 lease API (`/machines/v2`), which 3.x servers do not have. A 4.0 client whose `cosid.machine.guarder.safe-guard-duration` is below the server's `min-safe-guard-duration` gets `400` on `claims/expired`, so it fails to start when only expired machine ids are left; a 3.x client's safe guard is raised to the minimum instead.
- **Redis**: 4.0 adds a `cosid:{namespace}:lease` hash next to the 3.4 keys; nothing to do.
- **ZooKeeper and MongoDB**: the nodes and documents keep the 3.4 format; nothing to do.
- Expiry is judged on the timestamp 3.4 reads, and a new owner starts after it, so 4.0 never takes a machine id earlier than 3.4 would. A host whose clock runs ahead of the others delays the reuse of the machine ids it releases (the next owner waits until its clock passes them), as in 3.4.
- Do not run a 3.4 and a 4.0 instance with the same instance id at the same time: they could, rarely, write the same lease version.

## Removed

### MongoDB reactive support

`me.ahoo.cosid.mongo.reactive` (`MongoReactiveIdSegmentDistributorFactory`, `MongoReactiveMachineCollection`, the reactive initializers and `BlockingAdapter`) is removed: it only blocked on the reactive driver. Use the sync driver, `org.mongodb:mongodb-driver-sync`, with the classes in `me.ahoo.cosid.mongo`; the data format is the same. With the starter, selecting MongoDB while only the reactive driver is on the classpath fails at startup with a message pointing here.

### Thread-local grouped ids

`GroupedAccessor` is removed, and generating an id no longer publishes its group on the current thread. The group travels with the id instead:

| 3.x | 4.0 |
|---|---|
| `segmentId.generate()` then `GroupedAccessor.get()` | `segmentId.generateGrouped()` returns a `GroupedId` (group and value) |
| `groupedPrefixConverter.asString(id)` (group from the thread) | `converter.asString(id, group)` or `converter.asString(groupedId)`; `asString(long)` throws `UnsupportedOperationException` |
| `stringSegmentId.generateAsString()` | unchanged: a string segment id whose converter has a grouped prefix passes the group of the segment |

`SegmentId.generateGrouped()` has no default implementation any more: a custom `SegmentId` must implement it. A custom converter decorator should override `asString(long, GroupedKey)` and pass the group on. With the starter, `converter.group-prefix.enabled` on a segment id without `group.by` fails at startup.

### The 3.x machine id distributors

`SpringRedisMachineIdDistributor` (and its four `machine_id_*.lua` scripts), `JdbcMachineIdDistributor`, `ZookeeperMachineIdDistributor`, `MongoMachineIdDistributor` (with `MachineCollection` and `MongoMachineCollection`) and the proxy client `ProxyMachineIdDistributor` are removed. Use `LeaseStoreMachineIdDistributor` on the backend's `MachineLeaseStore` (`SpringRedisMachineLeaseStore`, `JdbcMachineLeaseStore`, `ZookeeperMachineLeaseStore`, `MongoMachineLeaseStore`, `ProxyMachineLeaseStore`), which the starter wires for each `cosid.machine.distributor.type`. They share the 3.x data, see **Rolling upgrade**. `JdbcMachineIdDistributor.ADD_STABLE_COLUMN_SQL` is now `JdbcMachineLeaseStore.ADD_STABLE_COLUMN_SQL`, `SpringRedisMachineIdDistributor.hashTag` is `RedisKeys.hashTag`, and `MachineCollection.COLLECTION_NAME` is `MachineOperates.COLLECTION_NAME`.

### APIs deprecated for removal in 3.x

| Removed | Use instead |
|---|---|
| `AbstractSnowflakeId.nextTime()` (no longer called since 3.4) | override `getCurrentTime()` to change the clock |
| `CosIdMachineIdLifecycle(MachineIdGuarder, MachineIdDistributor)` | `CosIdMachineIdLifecycle(MachineIdGuarder, MachineIdDistributor, GuardDistribute)` |

### Test segment distributors

`IdSegmentDistributor.Atomic` and `IdSegmentDistributor.Mock` moved out of `cosid-core` to the `cosid-test` artifact as `me.ahoo.cosid.test.segment.AtomicIdSegmentDistributor` and `me.ahoo.cosid.test.segment.MockIdSegmentDistributor`, with the same constructors.

### Sharding algorithms moved to `cosid-sharding`

`me.ahoo.cosid.sharding` (`ModCycle`, `IntervalTimeline`, `CachedSharding`, ...) moved from `cosid-core` to the new `me.ahoo.cosid:cosid-sharding` artifact, with the same package and class names. Add the dependency where you use them; the BOM manages its version. Integrations compiled against CosId 3.x, such as ShardingSphere's CosId algorithms, must be rebuilt against 4.0. Guava is now a dependency of `cosid-sharding` only.

### Accessor and annotations moved to `cosid-accessor`

`me.ahoo.cosid.accessor` (id field accessors, `CosIdAccessorRegistry`, the field parsers) and `me.ahoo.cosid.annotation` (`@CosId`, `@AccessorFactory`) moved from `cosid-core` to the new `me.ahoo.cosid:cosid-accessor` artifact, with the same package and class names. The starter, `cosid-mybatis` and `cosid-spring-data-jdbc` depend on it, so applications using them need no change; add it only where you use `@CosId` or the accessors without them.

### Guava in `cosid-core`, `cosid-accessor` and `cosid-jackson`

These artifacts no longer depend on Guava, and `@Beta` markers are gone. If your code used Guava only because CosId brought it in, add `com.google.guava:guava` to your own build. The store integrations and `cosid-sharding` still depend on it. `me.ahoo.cosid.internal` holds CosId's own helpers and is not a public API.

### `PrefetchWorkerExecutorService.DEFAULT`

Replaced by `PrefetchWorkerExecutorService.shared()`, which creates the shared executor (and its shutdown hook) on first use instead of when the class loads. `SegmentChainId` is now `AutoCloseable` and submits its prefetch job on the first generation instead of in the constructor: `close()` stops its background prefetch, generation keeps working, and the actuator delete operation closes a removed segment chain. A new constructor argument and the `cosid.segment.chain.prefetch-timeout` property (default `0`, none) bound each background prefetch.

## Changed defaults

| Property | 3.x | 4.0 |
|---|---|---|
| `cosid.jdbc.enabled` | `true` | `false` |
| `cosid.actuator.delete.enabled` | `true` | `false` |
| `cosid.proxy.server.auth.allow-anonymous` (new) | open without tokens | `false`: the proxy server fails to start without `cosid.proxy.server.auth.tokens` |
| `cosid.proxy.server.segment.max-step` | `0` (no limit) | `1000000000000`; `0` still means no limit |

Set them to `true` to keep the 3.x behavior. **Spring Data JDBC users must set `cosid.jdbc.enabled=true`**: with it off, CosId no longer fills the `@Id` property (or `@CosId` fields) of Spring Data JDBC entities, and an INFO at startup names those entities. With `cosid.actuator.delete.enabled` off, the `cosid` endpoint is read-only (`CosIdReadOnlyEndpoint`), and the 3.4 startup warning is gone.

**The proxy server fails closed**: configure `cosid.proxy.server.auth.tokens` (the distribution reads `COSID_PROXY_TOKEN`) and the same `cosid.proxy.token` on the clients, or set `cosid.proxy.server.auth.allow-anonymous=true` to keep the 3.x open API behind a trusted network. The distribution no longer opens JMX on port 5555 without authentication; see the proxy guide to enable it through `JAVA_OPTS`. `cosid.proxy.server.min-safe-guard-duration` and `max-clock-skew` must not be negative. The client's `cosid.proxy.host` defaults to `http://localhost:8688`.

**Ahead-of-time processing and native images** do not support `cosid.machine.distributor.type=proxy` or `cosid.segment.distributor.type=proxy` with the default CoApi clients: their `CoApiDefinition` cannot be generated. Since 4.1, set `cosid.proxy.client=http-interface` to create the proxy clients as plain beans, which Spring AOT processing supports (`lb://` hosts need CoApi).

## API changes

### `SnowflakeLayout`

`SnowflakeId.layout()` returns a `SnowflakeLayout(epoch, timestampBit, machineBit, sequenceBit)`, which also gives the maxima, the shifts and `isSafeJavascript()`. A custom `SnowflakeId` implements `layout()`; `getEpoch()`, `getTimestampBit()`, `getMachineBit()`, `getSequenceBit()`, `getMaxTimestamp()`, `getMaxMachineId()`, `getMaxSequence()` and `isSafeJavascript()` are now default methods built on it. `SnowflakeIdStateParser` and its subclasses have constructors taking a layout. A custom generator with its own layout must override `layout()`: the parsers, friendly ids and stats read the layout, so overriding only `getEpoch()` or the bit getters is ignored by them. Machine bits are limited to 31.

### String-only generators are not `IdGenerator`s

`CosIdGenerator` (and its decorators) and `UuidGenerator` now implement only `StringIdGenerator`, which `IdGenerator` extends; `StringIdGenerator` is `Statistical`. Their `generate()` and `idConverter()`, which always threw `UnsupportedOperationException`, are gone. `IdGeneratorProvider` holds `StringIdGenerator`s and has typed lookups:

| Injection point or call | 3.x | 4.0 |
|---|---|---|
| a Spring `IdGenerator` injection point | could resolve to the `CosIdGenerator` bean | never does: inject `CosIdGenerator` or `StringIdGenerator` for it |
| `provider.get(name)` | `Optional<IdGenerator>` | `Optional<StringIdGenerator>`; `get(name, IdGenerator.class)` for a `long` generator |
| `provider.getRequired(name).generate()` | | `provider.getRequired(name, IdGenerator.class).generate()` |
| `provider.getRequired(name).generateAsString()` | | unchanged |
| `provider.set(name, ...)`, `remove`, `entries()`, `getAll()` | `IdGenerator` | `StringIdGenerator` |
| `provider.getShare()`, `setShare(...)` | `IdGenerator` | unchanged; `set(SHARE, ...)` with a string-only generator throws `IllegalArgumentException` |
| `UuidGenerator.INSTANCE` | `IdGenerator` | `StringIdGenerator` |
| `LazyIdGenerator.tryGet(...)` | `IdGenerator` | `StringIdGenerator`; `generate()` and `getActual()` on a string-only generator throw `CosIdException`, `generateAsString()` works |

A typed lookup of a generator with another type throws `IllegalArgumentException` naming both types. `@CosId` fields of type `String` keep working with the `cosid` generator; `long` and `int` fields need an `IdGenerator`. A `long` or `int` field bound to a string-only generator fails with a `CosIdException` naming the field and the generator: for Spring Data JDBC entities (`cosid.jdbc.enabled=true`) at startup, since the starter registers the accessors of the mapping context entities; for accessors registered up front (for example by `CosIdScanner`) when they are registered; and otherwise, as with MyBatis, on the first insert.

**Binary compatibility**: `IdGeneratorProvider.set(String, IdGenerator)` is removed (`set(String, StringIdGenerator)` takes its place), and `getRequired(String)`, `remove(String)` and `LazyIdGenerator.tryGet(boolean)` return `StringIdGenerator` now. Code and libraries compiled against 3.x that call them fail with `NoSuchMethodError` and must be rebuilt against 4.0; for example ShardingSphere's `shardingsphere-sharding-cosid` calls `LazyIdGenerator.tryGet(boolean)`.

### Machine id leases

`Lease` keeps the watermark (the last timestamp the machine id may have been used for, which only grows), the renewal time (the store time that decides expiry) and the version apart; `getLastTimestamp()` is replaced by `getWatermark()` and `getRenewedAt()`, and the constructor takes all three. Renewing no longer moves the watermark, and `MachineLeaseStore.release(lease, watermark)` names its argument for what it is. A custom `MachineLeaseStore` follows the time contract in its javadoc and must pass `MachineLeaseStoreSpec`. The built-in stores keep what 3.4 reads, see **Rolling upgrade**.

With the starter, `cosid.machine.distributor.type` `redis`, `jdbc`, `zookeeper` and `mongo` run on the lease stores: the beans keep their names (`springRedisMachineIdDistributor`, `jdbcMachineIdDistributor`, `zookeeperMachineIdDistributor`, `mongoMachineIdDistributor`) but are `LeaseStoreMachineIdDistributor`s, and each store is a bean of its own (`springRedisMachineLeaseStore`, `jdbcMachineLeaseStore`, `zookeeperMachineLeaseStore`, `mongoMachineLeaseStore`). The same holds for `proxy`: `proxyMachineIdDistributor` is a `LeaseStoreMachineIdDistributor` on the new `proxyMachineLeaseStore` bean. Inject `MachineIdDistributor` rather than the old concrete types; any `MachineIdDistributor` bean of yours replaces the built-in one.

| Property | 4.0 |
|---|---|
| `cosid.machine.distributor.redis.timeout`, `.zookeeper.timeout`, `.mongo.timeout` | bound every lease store call and must be positive: `0` fails startup naming the property |
| `cosid.machine.distributor.redis.distribute-timeout` | bounds the distribution at startup, as in 3.4, and must be positive now: `0` fails startup, since a re-claim can run under the guard lock; `redis.timeout` bounds everything else |
| `cosid.machine.distributor.jdbc.server-time-sql` | new: the query for the database clock, chosen from the database product (PostgreSQL, MySQL or MariaDB) when unset; other databases must set it |

### Store type properties

`cosid.machine.distributor.type` and `cosid.segment.distributor.type` are strings now, compared by their letters and digits without case, as Spring binds enums: `stateful_set`, `stateful-set`, `STATEFUL_SET`, `statefulSet` and `statefulset` all select the StatefulSet distributor, as they did in 3.x. The type also names an application's `CosIdStoreProvider`, so `cosid.machine.distributor.provider` and `cosid.segment.distributor.provider` are removed: startup fails naming the `type` setting to use instead. In code:

| 3.x | 4.0 |
|---|---|
| `MachineProperties.Distributor.Type` (enum), `getType()`/`setType(Type)` | `String getType()`/`setType(String)`, constants `MachineProperties.Distributor.MANUAL`, `STATEFUL_SET`, `JDBC`, `MONGO`, `REDIS`, `ZOOKEEPER`, `PROXY` |
| `SegmentIdProperties.Distributor.Type` (enum), `getType()`/`setType(Type)` | `String getType()`/`setType(String)`, constants `SegmentIdProperties.Distributor.REDIS`, `JDBC`, `MONGO`, `ZOOKEEPER`, `PROXY` |
| `MachineProperties.Distributor.PROVIDER`, `getProvider()`/`setProvider()` (and the segment ones) | removed; `REMOVED_PROVIDER` names the old key |
| `CosIdStoreProviders.storeType(String, Enum)` | `storeType(PropertyResolver, typeKey, providerKey, type, defaultType)`, see `StoreTypes` |
| `SnowflakeIdProperties.getZoneId()`/`setZoneId(String)` | `ZoneId getZoneId()`/`setZoneId(ZoneId)` |

`cosid.snowflake.zone-id` binds to a `ZoneId`, so an unknown zone fails at startup instead of when the first friendly id is built.

### Segment and snowflake id beans

The `{name}SegmentId` and `{name}SnowflakeId` beans are bean definitions now, registered by `SegmentIdBeanDefinitionRegistrar` and `SnowflakeIdBeanDefinitionRegistrar` for the ids in the configuration properties. Each definition is a factory method on the `segmentIdBeanRegistrar`/`snowflakeIdBeanRegistrar` bean, so the registration needs no other bean and works with ahead-of-time processing. Other beans can `@DependsOn("orderSegmentId")`, and closing the context closes the segment ids, which stops a segment chain's background prefetch (`StringSegmentId` is `AutoCloseable` and closes the id it decorates). Closing the context also removes its ids from the `IdGeneratorProvider`, unless the provider maps a name to another instance by then. The ids are created with the other singletons, so code that reads them from the `IdGeneratorProvider` while the context starts should depend on their beans.

`CustomizeSegmentIdProperties` and `CustomizeSnowflakeIdProperties` are ordinary beans, applied to the `SegmentIdProperties` and `SnowflakeIdProperties` beans when the registrar beans are created. An id a customizer adds is registered in the `IdGeneratorProvider` only, not as a bean; declare it in the configuration properties to have a bean.

The public constructors and `register()` of `SegmentIdBeanRegistrar` and `SnowflakeIdBeanRegistrar` are removed, and the constructors of `CosIdSegmentAutoConfiguration` and `CosIdSnowflakeAutoConfiguration` changed. To add ids in code, use a `CustomizeSegmentIdProperties`/`CustomizeSnowflakeIdProperties` bean, or `IdGeneratorProvider.set`.

## Common startup errors

| Error message contains | Fix |
|---|---|
| `Table cosid_machine has no lease columns` | Run the lease columns `ALTER TABLE` of **Rolling upgrade** (JDBC), then start again |
| `Table cosid_machine has no stable column` | Run the `stable` column `ALTER TABLE` of **Rolling upgrade** (JDBC) |
| `[cosid.machine.distributor.provider] was removed in 4.0` (or `cosid.segment.distributor.provider`) | Set the `type` the message names instead; it also selects your `CosIdStoreProvider` by its `getType()` |
| `must be positive: the machine id lease store holds a lock during each call` | Set the named timeout (`cosid.machine.distributor.redis.timeout`, `redis.distribute-timeout`, `zookeeper.timeout`, `mongo.timeout`, `cosid.proxy.read-timeout`) to a positive duration |
| `CosId's MongoDB reactive support was removed in 4.0` | Add `org.mongodb:mongodb-driver-sync`, see **MongoDB reactive support** |
| `has converter.group-prefix enabled but no group` | Set `group.by` on that segment id, or turn `converter.group-prefix.enabled` off |

The API diff against 3.4 is reported on every pull request to `main` (the **API Diff** workflow).
