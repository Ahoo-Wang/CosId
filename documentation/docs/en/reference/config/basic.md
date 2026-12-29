# Configuration Reference: Runtime, Stores, Machine

Every `cosid.*` property of the Spring Boot starter, with its default, as bound by the `CosIdProperties` records of
`cosid-spring-boot-autoconfigure`. Generators and codecs: [generators](generators.md). cosid-server:
[`cosid.server.*`](server.md). Durations take Spring's forms (`500ms`, `2s`, `1m`, ISO-8601).

A `cosid.*` key that binds to nothing fails startup, so a typo does not fall back to a default silently. The
exceptions are `cosid.stores.<name>.options.*` (each backend checks its own, below), the keys of the integrations and
the server listed below, and system properties and environment variables, which the rest of the process shares.

## Top level

| Property | Default | Meaning |
|---|---|---|
| `cosid.enabled` | `true` | the master switch; generators, stores and machines have no switches of their own, the integrations do ([below](#integrations)) |
| `cosid.namespace` | `spring.application.name`, else `cosid` with a `WARN` | isolates slots and keys: every instance of one application uses the same one; a namespace is 1 to 100 letters, digits, `.`, `_`, `:`, `-`, starting with a letter or digit (what every backend stores), for named machines too; an application name that is no valid namespace fails startup: set `cosid.namespace` |
| `cosid.stores.<name>.*` | | the stores, by name (below) |
| `cosid.machine.*` | | the default machine slot, needed by time-based generators (below) |
| `cosid.machines.<name>.*` | | named machine slots, each in a namespace of its own (below) |
| `cosid.generators.<name>.*` | | the generators, by name ([generators](generators.md)); `default` is the primary bean |
| `cosid.metrics.generated.enabled` | `false` | count every generator's ids as `cosid.generator.generated`; adds a counter to each call |

## Stores: `cosid.stores.<name>`

| Property | Default | Meaning |
|---|---|---|
| `type` | | required: `jdbc`, `redis`, `mongo`, `zookeeper`, `remote`, or a `StoreProvider` bean's type |
| `timeout` | `2s` | positive duration for every store operation; at most the `reserve-timeout` of the segments on it |
| `client` | | the bean used as the client; by default the single (or `@Primary`) bean of the type's client in this context or an ancestor (`DataSource`; Lettuce `AbstractRedisClient` or `RedisConnectionFactory`; `MongoClient`; `CuratorFramework`); `remote` takes no client |
| `options.*` | | backend options, strings |

Backend options: case, `-` and `_` do not count, so `init-schema`, `INIT_SCHEMA` and the environment variable
`COSID_STORES_DB_OPTIONS_INITSCHEMA` all set `initSchema`; `.` still separates (`retry.baseSleepTime`). A key the
backend does not know fails startup and lists the ones it does:

| Type | Options (default) |
|---|---|
| `jdbc` | `url`, `username`, `password`; `dialect` (detected); `initSchema` (`false`); `rangeTable` (`cosid_range`), `slotTable` (`cosid_slot`), `namespaceTable` (`cosid_namespace`); `fetchPlan` (`statement`; `transaction` behind an SQL proxy) |
| `redis` | `uri`; `cluster` (`false`); `wait` (`auto` / `off` / non-negative replica count); `sweepBatch` (`16`) |
| `mongo` | `uri`; `database` (`cosid_db`); `writeConcern` (`majority`; weaker acknowledged settings log a `WARN`; unacknowledged/`0` is rejected) |
| `zookeeper` | `connectString` (`localhost:2181`); `sessionTimeout` (`60s`); `connectionTimeout` (`15s`); `blockUntilConnectedWait` (`10s`); `retry.baseSleepTime` (`100ms`), `retry.maxRetries` (`5`), `retry.maxSleep` (`500ms`) |
| `remote` | `baseUrl` (required); `token`; `connectTimeout` (`5s`); `requestTimeout` (the store `timeout`) |

## Machine slot: `cosid.machine`

Exactly one of `leased` and `static`. A runtime with an enabled time-based generator (`snowflake`, `cosid80`) that
chooses no named machine needs it. Without one, no slot is taken. `cosid.machine.namespace` (default `cosid.namespace`)
moves the slot into another namespace (setting it without `leased` or `static` fails validation).

### `cosid.machine.leased`

| Property | Default | Meaning |
|---|---|---|
| `store` | | required: the store name the slot is leased from |
| `bits` | `10` | `1` to `30`; slots are `[0, 2^bits)`; `slot-offset + 2^bits` must fit each time-based layout's `node-bits` |
| `ttl` | `30s` | positive duration; the lease time to live, renewed every `ttl/3` |
| `tolerance` | `1s` | non-negative duration; the window ceiling lies this far past the expiry (D20); one value per namespace |
| `acquire-timeout` | the `ttl` | non-negative duration; how long startup waits for a slot while every slot is held; `0s` tries once; align it with the startup probe of a rolling update |
| `slot-offset` | `0` | non-negative integer; added to the slot to give the node of the ids (`[slot-offset, slot-offset + 2^bits)`), apart from 4.x machine ids during a rolling migration; one value per namespace, never changed once used |
| `preferred-slot` | none | slot in `[0, 2^bits)` to try first, such as a StatefulSet ordinal (`${POD_ORDINAL:}`) |
| `owner-key` | `host:port`, else `host:pid` | non-blank logical identity, for sticky slot choice and observation |

### `cosid.machine.static`

| Property | Default | Meaning |
|---|---|---|
| `bits` | `10` | `1` to `30`; the slot bits |
| `slot` | | required: slot in `[0, 2^bits)`, kept unique by the deployment |
| `state-file` | none | the window file; **without it, no protection against a clock set back across restarts** |
| `ahead` | `10s` | at least `2ms`; how far ahead the ceiling is written |
| `not-before` | none | the `Instant` floor while the state file does not exist yet (written by the migration tool) |

## Named machines: `cosid.machines.<name>`

A slot of its own for generators that choose it with `cosid.generators.<g>.machine: <name>`, such as a slot in a
namespace shared by several services for `cosid80` ids unique across them. The name `default` is reserved for
`cosid.machine`. Only the machines an enabled generator chooses start, so one configuration can serve services that do
not use them all.

| Property | Default | Meaning |
|---|---|---|
| `namespace` | | required: the namespace of the slot, unique among all machines in the runtime; every service sharing it uses the same `bits`, `tolerance` and `slot-offset` |
| `leased.*` | | as `cosid.machine.leased` |
| `static.*` | | as `cosid.machine.static`; two static machines need two distinct state files |

```yaml
cosid:
  machine:
    leased: { store: cache }
  machines:
    global:
      namespace: global-ids
      leased: { store: cache, slot-offset: 1024 }
  generators:
    token: { strategy: cosid80, machine: global }
```

A restricted cosid-server token must list both namespaces (`[order-service, global-ids]`).

## Integrations

| Property | Default | Meaning |
|---|---|---|
| `cosid.mybatis.enabled` | `true` | the MyBatis interceptor, when `cosid-mybatis` and MyBatis are present |
| `cosid.mybatis.list-key` | `list` | the parameter key of batch inserts |
| `cosid.jdbc.enabled` | `false` | the Spring Data JDBC callback (off by default; logs an `INFO` notice when off) |
| `cosid.jdbc.id-generator` | `default` | the generator of an unset `@Id` without `@CosId` |
| `cosid.activiti.enabled` | `true` | the Activiti id generator |
| `cosid.activiti.generator-name` | `default` (system property `cosid.activiti`) | the generator of Activiti's ids |
| `cosid.flowable.enabled` | `true` | the Flowable id generator |
| `cosid.flowable.generator-name` | `default` (system property `cosid.flowable`) | the generator of Flowable's ids |
| `cosid.axon.generator-name` | `default` (system property `cosid.axon`) | the Axon identifier factory's generator |

## Actuator

| Property | Default | Meaning |
|---|---|---|
| `management.health.cosid.enabled` | `true` | the `cosid` health indicator (`/actuator/health/cosid`) |
| `management.endpoints.web.exposure.include` | Spring's | add `cosid` to expose `/actuator/cosid` |
