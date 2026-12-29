# Getting Started

CosId 5 requires **Java 21** or later. With Spring Boot, CosId 5.1.2+ requires **Boot 4.2.1** or later (5.0.0–5.1.1
required Boot 4.1.2+; Boot 4.0.x is not supported, D49).

::: tip CosId 5
CosId 5 is generally available. The Java API, the `cosid.*` configuration and the storage formats and protocols are
stable: later 5.x releases only add to them. Coming from 4.x? See [the migration guide](migration/from-4x.md) and the
offline `cosid-migration` tool; 4.x stays in maintenance
([4.x docs](https://github.com/Ahoo-Wang/CosId/tree/4.x/documentation/docs/en)).
:::

## 1. Add the dependencies

Every artifact has the group `me.ahoo.cosid`; `cosid-bom` aligns their versions. Add the starter and the store(s) you
use: there is one starter, and stores are separate artifacts, the way a JPA starter needs a database driver. (If you
only use `uuidv7` or `machine.static`, no store artifact is required.)

::: code-group

```kotlin [Gradle (Kotlin)]
dependencies {
    implementation(platform("me.ahoo.cosid:cosid-bom:__COSID_VERSION__"))
    implementation("me.ahoo.cosid:cosid-spring-boot-starter")
    implementation("me.ahoo.cosid:cosid-store-jdbc")   // or -redis, -mongo, -zookeeper, -remote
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
        <artifactId>cosid-store-jdbc</artifactId>
    </dependency>
</dependencies>
```

:::

## 2. Configure

Declare each store once, then the machine slot (for time-based generators), then the generators. This uses the
application's `DataSource`:

```yaml
cosid:
  namespace: shop                 # isolates the slots and keys of one application
  stores:
    db:
      type: jdbc                  # uses the context's DataSource
      timeout: 2s
      options:
        initSchema: true          # creates the three tables; in production run schema-<dialect>.sql instead
  machine:
    leased:
      store: db                   # the machine slot is leased from the store, renewed every ttl/3
  generators:
    default:                      # "default" is the primary IdGenerator bean
      strategy: snowflake
      codec:
        - radix: { radix: 62, width: 11, pad-start: true }
    order:
      strategy: segment
      store: db
```

## 3. Use it

Every generator is registered as a Spring bean named after it: `IdGenerator` for `snowflake`, `segment` and `custom`
(`default` is primary), `PartsIdGenerator` for `cosid80`, `GroupedIdGenerator` for `periodic-segment`, and
`UuidV7Generator` for `uuidv7`. `CosIdRuntime` gives the text views (`stringGenerator(name)` for `long` generators, or
`text(name)` for **every** strategy):

```java
@Service
public class OrderService {
    private final IdGenerator ids;          // "default"
    private final IdGenerator orderIds;
    private final CosIdRuntime runtime;

    public OrderService(IdGenerator ids, @Qualifier("order") IdGenerator orderIds, CosIdRuntime runtime) {
        this.ids = ids;
        this.orderIds = orderIds;
        this.runtime = runtime;
    }

    public void place() {
        long id = ids.generate();                                     // a 63-bit Snowflake id
        String text = runtime.stringGenerator("default").generate();  // 11 base-62 digits
        long orderNo = orderIds.generate();                           // 1, 2, 3, ...
    }
}
```

Fields annotated `@CosId` are filled by `runtime.filler()`, and automatically by the MyBatis and Spring Data JDBC
integrations before an insert: see [@CosId field filling](integrations/annotation.md).

## Without Spring

`CosIdRuntime` is the one assembly path; Spring only binds `cosid.*` to a `RuntimeSpec`. The same configuration in
plain Java:

```java
RuntimeSpec spec = RuntimeSpec.builder("shop")
    .store("db", StoreSpec.builder("jdbc").option("initSchema", "true").build())
    .machine(MachineSpec.Leased.builder("db").build())        // default 10 bits, ttl 30s, tolerance 1s
    .generator("default", GeneratorSpec.Snowflake.builder()
        .codec(List.of(new CodecSpec.Radix(62, 11, true)))
        .build())
    .generator("order", GeneratorSpec.Segment.builder("db").build())
    .build();

RuntimeOptions options = RuntimeOptions.builder()
    .client("db", dataSource)                                 // existing clients by store name
    .build();

try (CosIdRuntime runtime = CosIdRuntime.start(spec, options)) {
    long id = runtime.generator("default").generate();
    String order = runtime.stringGenerator("order").generate();
}
```

Without a client, a store opens its own connection from its options (`url`, `uri`, `connectString`). `close()` stops
the generators, releases the slot with the exact last issued timestamp (so the next holder can start right after it),
and closes the stores and executor that the runtime opened. See [The Runtime](concepts/runtime.md).

## Next

- [Layouts and Codecs](concepts/layout-and-codecs.md), [Machine Slot Lease](concepts/slot-lease.md),
  [Segments and Periodic Segments](concepts/segment.md): the invariants behind each strategy and how to tune it.
- [Choosing a Backend](backends/index.md): supported versions and durability preconditions of each store.
- [Production Checklist](operations/production.md) before going live.
- [Examples](https://github.com/Ahoo-Wang/CosId/tree/main/examples):

  | Example | Run |
  |---|---|
  | `segment-jdbc` | `./gradlew :examples:segment-jdbc:bootRun` |
  | `snowflake-redis` | `REDIS_URI=redis://localhost:6379 ./gradlew :examples:snowflake-redis:bootRun` |
  | `server` (a client of cosid-server, which the compose file starts too) | `./gradlew :server:dockerImage :examples:server:bootJar && docker compose -f examples/server/compose.yaml up` |
  | `smoke/plain-stores` (a test only, of the published Redis and ZooKeeper stores without a BOM; needs Docker) | `./gradlew publishAllPublicationsToProjectBuildRepoRepository && ./gradlew -p smoke/plain-stores -Pcosid.version=__COSID_VERSION__ -Pcosid.repo=$PWD/build/repos test` |
