# cosid-migration

The offline 4.x → 5.0 migration tool ([09-migration.md](../docs/architecture/09-migration.md)), the only bridge
between the two versions (D1). An executable fat jar, not published as a library:

```bash
./gradlew :migration:shadowJar          # migration/build/libs/cosid-migration.jar, Java 21
java -jar cosid-migration.jar --help
```

It reads the 4.x formats itself (read-only, except for sealing) and writes the 5.0 schemas of `store/*` through a narrow
admin path of its own: it only ever raises `next` and `next_floor` (`max(current, planned)`), so every command can run
again. Source and target can be different store types (Redis → JDBC and so on).

The one hard constraint: **ids issued after the migration never collide with ids 4.x issued** (09 §1):

| # | Constraint | How |
|---|---|---|
| M1 | segments: 5.0's first range is past everything 4.x reserved | `next = lastMaxId + 1 + gap` per key |
| M2 | time-based ids: 5.0's first timestamp is after every 4.x timestamp | every slot of the namespace gets `next_floor = W` |
| M3 | 5.0 and 4.x time-based ids do not meet in one column | 4.x layouts and epochs are kept (D16); `plan` validates others |

`W = max(T_apply, T4 + 1s) + sourceSkew`: `T_apply` is the target store's clock when `apply` writes, `T4` the largest
timestamp of the 4.x machine records, `sourceSkew` (10s) the clock skew 4.x allowed.

## Operator runbook (运维手册)

1. **Stop every 4.x instance of the namespace**, including segment-only services and Manual / StatefulSet instances,
   which leave no machine record behind. 4.x and 5.0 never share a namespace.
2. **Plan** (read-only on both stores) with the 4.x configuration, so that layouts (M3), group patterns and the share are
   known:
   ```bash
   java -jar cosid-migration.jar plan --from redis://redis-4x:6379 --to jdbc:mysql://db/cosid --to-option user=cosid \
     --namespace shop --layout-config application.yaml
   ```
   Read the report: every key with its new key and value, `NOT MIGRATED` keys and why, the W estimate, the layout checks
   and the warnings. Fix what it asks for (`--rename`, `--group-pattern`, `--slot-bits`, `--tolerance`) and plan again.
   A segment in a namespace of its own needs a decision before `apply`:
   [a counter several services share](#a-segment-counter-several-services-share).
   Passwords: `--from-option password=...` / `--to-option password=...` or `COSID_MIGRATION_FROM_PASSWORD` /
   `COSID_MIGRATION_TO_PASSWORD`, on every command; they are never written to `plan.json`.
3. **Apply**:
   ```bash
   java -jar cosid-migration.jar apply --plan plan.json --confirm-stopped --layout-config application.yaml
   ```
   It watches the 4.x store for `--observe` (2 minutes) and aborts if anything moved: a 4.x instance still runs. It then
   seals each 4.x segment (`+ 2^40`), raises the 5.0 keys, and prepares the slots with `next_floor = W`. If it stops half
   way (a crash, a timeout), run it again: each seal is recorded in a sibling `.seals.json` checkpoint so the rerun skips
   only segments it already sealed, and the target only ever rises.
4. **Verify**: `java -jar cosid-migration.jar verify --plan plan.json --result apply-result.json` (exit code 1 on a
   problem). It reads both stores again and checks M1–M3, and that no 4.x segment or machine record moved after the
   migration; it stays valid after 5.0 started.
5. **Convert the configuration**:
   ```bash
   java -jar cosid-migration.jar config --input application.yaml --result apply-result.json --output application-5.yaml --zone Asia/Shanghai
   ```
   Everything it could not convert as is sits as comments at the top of the output: review them. A static slot gets
   `not-before: W`.
6. **Start 5.0.** The first time-based id waits until the clock passes W, at most about `sourceSkew`.
7. Later, as an offline maintenance step **with every 5.0 instance stopped** (a store must never see a key's node
   deleted while it uses the key), physically remove sealed period keys of past periods (D23):
   `java -jar cosid-migration.jar purge --to jdbc:... --namespace shop --before 20250101 --dry-run`, then with
   `--confirm-stopped` instead of `--dry-run`.

**Rollback** to 4.x, after stopping 5.0: sealed segments are safe, the seal moved the 4.x values `2^40` up. **Without
the seal (`--no-seal-source`) 4.x would issue again what 5.0 issued from `lastMaxId + 1`**: before starting 4.x, move
each migrated 4.x value above everything 5.0 reserved on the key (add the seal gap by hand; the commands per backend
are in the migration guide, "Rollback"). For time-based ids, wait until the last 5.0 ceiling has passed (the lease
`ttl` plus `tolerance`, 31s by default) before starting 4.x again.

**A forgotten 4.x instance** after `apply --observe 0`: the seal keeps its new ranges `2^40` above 5.0's, and `verify`
reports the segment as grown. It cannot keep its time-based ids apart, which is what the quiet period is for.

## Stores

| Location | 4.x data read | 5.0 data written |
|---|---|---|
| `jdbc:<url>`, options `user`, `password` | `cosid(name = '{ns}.{name}', last_max_id)`, `cosid_machine` (`segmentTable` / `machineTable` options rename them) | `cosid_range`, `cosid_slot`, `cosid_namespace` (`rangeTable` / `slotTable` / `namespaceTable`; `initSchema=true` creates them; `dialect` overrides the detection) |
| `redis://` / `rediss://`, option `cluster=true` | `cosid:{ns.name}.adder`; `cosid:{ns}:itc_idx`, `:revert`, `:adder`, `:stable`, `:lease` | `cosid:{key}` and `cosid:{key}:sealed`; `cosid:{ns}:meta`, `:slot`, `:free` (rows encoded by store/redis `slot-row.lua`) |
| `mongodb://`, option `database` (`cosid_db`) | `cosid {_id: '{ns}.{name}', lastMaxId}`, `cosid_machine` | `cosid_range`, `cosid_namespace`, `cosid_slot` (+ its indexes) |
| `zookeeper://host:port[/chroot]` | `/cosid/{ns}.{name}` (8-byte counter), `/cosid/{ns}/__itc_idx`, `__revert`, `__counter`, `__stable` | `/cosid/range/{key}`, `/cosid/slot/{ns}` and its slot nodes |

The options are checked as the 5.0 stores check theirs: case, `-` and `_` do not count (`range-table` is `rangeTable`),
and any key the side does not read is refused, so a misspelt table name cannot leave the data in the default table.

Redis writes (the 4.x seal, the 5.0 raise, the slot preparation) wait for a replica: when the written node has a
connected replica, each write is followed by `WAIT 1`, and the step stops with an error if no replica acknowledges
within 5 s, since a failover would lose the write. It also stops when the connection is lost during the write or its
`WAIT`: `WAIT` counts the writes of its own connection only, so what it answers after a reconnect says nothing. Check the
replication and run the step again: a raise and a slot preparation are made again, and a seal is added once more, so each
seal that a failed run had made moves the first 5.0 id of its segment up by the seal gap. A node without replicas is not
waited for. In a cluster the write and its `WAIT` go over the connection to the primary of the key's slot.

Key mapping (09 §4.1): `{ns}.{name}` → `{ns}/{name}`; grouped `{ns}.{name}@{groupKey}` → `{ns}/{name}/{period}`, every
period, past ones included. A group key must be a 5.0 preset (`yyyy`, `yyyyMM`, `yyyyMMdd`), or its 4.x pattern is named
(`group.pattern` of `--layout-config`, or `--group-pattern name=yyyy-MM-dd`) and the key is reformatted to the preset of
the granularity it holds (quoted text such as `yyyy'-period'` is no field). 4.x formatted the text of a pattern, such as
`MMM`, in its JVM's default format locale: name it with `--group-locale fr-FR` (the root locale by default); plan records
it, and apply reads the keys in it too. The 4.x share `__share__` becomes `default` (`segment-share` when the 4.x snowflake share is also
enabled; `--rename` overrides). 5.0 generator names cannot contain `/`. Keys that do not map are listed, never migrated.

## `plan.json`

| Field | Meaning |
|---|---|
| `format` | `cosid-migration-plan/1` |
| `createdAt` | ISO-8601 |
| `namespace` | the namespace, the same in 4.x and 5.0 |
| `source`, `target` | `{type, url, options}` without passwords |
| `slots` | `{bits, limit, toleranceMillis}` the 5.0 namespace gets: `--slot-bits` (the 4.x `machine-bit`, 10 by default), `--tolerance` (1s) |
| `renames` | 4.x name → 5.0 generator name |
| `groupPatterns` | 5.0 generator → 4.x group key pattern |
| `segments[]` | `{sourceName, generator, period, targetKey, lastMaxId, next, targetNext}`: `next = lastMaxId + 1` before `--gap`; `targetNext` what the target already has |
| `unrecognized[]` | keys not migrated, with the reason |
| `machines` | `{records, maxTimestamp (T4), targetNow, sourceSkewMillis, estimatedW}` |
| `layouts[]` | `{generator, source, target, ok, reason}`, M3 per time-based generator |
| `warnings[]` | everything else to read |
| `shared` | the plan of a namespace of its own itself (the shared `cosid.generator.namespace`, a snowflake's): `{maxMachineId, recommendedOffset, nodeBits, rolling, legacyCap, headroom, guaranteed}` |
| `generatorNamespace`, `machineNamespaces` | the namespaces of their own of the service's generators as the target records them, `{namespace, limit, toleranceMillis, slotOffset}`, `machineNamespaces` by 5.0 machine name (`generatorNamespace` is its `generator`; a plan of 5.0.0-rc.1 has that one only) |

## `apply-result.json`

| Field | Meaning |
|---|---|
| `format` | `cosid-migration-result/1` |
| `planSha256` | SHA-256 of the plan file applied; `verify` checks it |
| `namespace`, `source`, `target` | as in the plan |
| `appliedAt` | `T_apply`, the target store clock, epoch milliseconds |
| `sourceMaxTimestamp` | T4 |
| `sourceSkewMillis`, `gap`, `sealed`, `sealGap`, `observedMillis` | the apply options as they ran |
| `w`, `notBefore` | W in epoch milliseconds and ISO-8601 (`cosid.machine.static.not-before`) |
| `slots` | `{bits, limit, toleranceMillis}` |
| `segments[]` | `{sourceName, targetKey, lastMaxId, next, targetNext, sealedAt}`: `lastMaxId` bounds what 4.x reserved before the seal, `next = lastMaxId + 1 + gap`, `targetNext` the target after the write, `sealedAt` the 4.x value after the seal |
| `machineTarget` | where the slots went when not in `target` (`--machine-to`) |
| `generatorNamespace`, `machineNamespaces` | as in the plan, as `apply` found them prepared: `config` writes `cosid.machines.<machine>` from them |
| `confirmedExclusive[]` | the 4.x namespaces of `--confirm-exclusive`: `config` converts their segments on it; missing in results before 5.1.2, whose `apply` did not ask |
| `warnings[]` | everything else to read |

## Commands

```bash
plan    --from <4.x> --to <5.0> --namespace <ns> [--output plan.json] [--layout-config <4.x yaml|properties>]
        [--machine-from <4.x machine store>] [--machine-to <5.0 slot store>]
        [--target-config <5.0 yaml>] [--slot-bits 10] [--tolerance 1s] [--source-skew 10s]
        [--rename old=new]... [--group-pattern generator=pattern]... [--group-locale tag] [--from-option k=v]... [--to-option k=v]...
apply   --plan plan.json --confirm-stopped [--observe 2m] [--gap 0] [--source-skew 10s] [--no-seal-source]
        [--seal-gap 1099511627776] [--result apply-result.json] [--layout-config ..] [--target-config ..]
        [--allow-unmigrated <4.x key>]... [--confirm-exclusive <4.x namespace>]... [options]
verify  --plan plan.json --result apply-result.json [options]
config  --input application.yaml --result apply-result.json --output application-5.yaml [--zone <zone>] [--allow-new <generator>]...
        [--confirm-exclusive <4.x namespace>]...
purge   --to <5.0> --namespace <ns> --before <period> (--confirm-stopped | --dry-run) [--to-option k=v]...
```

Exit codes: 0 done, 1 a check failed or the command aborted, 2 a usage error.

What keeps a plausible configuration from issuing 4.x ids again (pre-RC review):

- **Namespaces of their own.** A 4.x definition with `namespace: other` keeps its keys as `other.{name}` (and a snowflake
  its machine id in `other`). With `--layout-config`, `plan` reads those namespaces too and maps `other.{name}` to
  `{ns}/{name}`, the generator 5.0 gives it; a key `shop.v2.order` of namespace `shop.v2` is not taken for a segment
  `v2.order` of `shop`. Without `--layout-config` a dotted segment name is reported. 5.0 counts such a segment for this
  service alone, so `apply` and `config` refuse it without `--confirm-exclusive other`
  ([below](#a-segment-counter-several-services-share)).
- **A CosIdGenerator in a namespace of its own** (`cosid.generator.namespace` other than `cosid.namespace`, D37): 4.x
  shares its machine ids across services to keep their 80-bit ids apart; 5.0 keeps them in the named machine
  `cosid.machines.generator`. Migrate the shared namespace **once**, before any service: `plan --namespace <shared>
  --layout-config <a service's yaml>` reads the largest 4.x machine id M there. The default slot offset puts the 5.0 slots at
  the top of the nodes, `2^node-bits - 2^bits` (`2^20 - 1024` with the 4.x defaults), which leaves 4.x the most room
  below them; `--slot-offset` overrides it, above M with `offset + 2^bits <= 2^node-bits`. `plan` reports and records the
  `headroom`, `offset - (M + 1)`: how many more machine ids 4.x can hand out before its nodes meet 5.0's, loudly when it
  is below `2^bits`. 4.x could hand out ids up to its hard cap `2^(cosid.generator.machine-bit)`, which `config` keeps as
  `node-bits`, so the separation is not by construction (`guaranteed: false`): 4.x must stay below the offset. With an offset, `apply` needs no `--confirm-stopped` and
  watches no quiet period: 4.x keeps running while each service moves, and `verify` fails once 4.x hands out a machine
  id at or above the offset. `--slot-offset 0` migrates it at once,
  every sharing service stopped. Each service's `apply` then refuses unless the shared namespace is prepared as its plan
  saw it, and `config` writes `cosid.machines.generator` (with that `slot-offset`) and `machine: generator` on cosid80.
  With the CosIdGenerator disabled, the machine records of that namespace count for T4 and the quiet period.
- **A snowflake in a namespace of its own** (R2-parity-01): 4.x distributed its machine id there with its own
  `machine-bit`, possibly shared across services. It is migrated the same way, once, before each service; its slot bits
  default to that `machine-bit` (the fewest of the snowflakes sharing it), so the default offset is 0 and it migrates
  at once. `config` writes it as the named machine `cosid.machines.<namespace>` (characters other than letters, digits
  and `-` become `-`) and `machine: <that name>` on each snowflake there; a static default machine gives it a static
  slot `${COSID_<NAME>_SLOT}`.
- **CosIdGenerator bits.** `config` keeps the 4.x `timestamp-bit`, `machine-bit`, `sequence-bit` and
  `sequence-reset-threshold` (a threshold beyond the sequence range is taken as its largest value) and the friendly
  `pad-start`; bits whose time and sequence exceed 63 are refused by `plan` and `config`.
- **The share.** `__share__` is `default`, or `segment-share` when the 4.x snowflake share is enabled too: `plan`
  refuses it without `--layout-config` or `--rename __share__=<generator>`.
- **Keys that do not map** (a group pattern 5.0 cannot read, a name with `/`): `apply` aborts unless each is named with
  `--allow-unmigrated <ns>.<name>`; `verify` reports any 4.x key the result does not have, such as one created after
  `apply` by an instance left running.
- **Separate 4.x stores.** With `--layout-config`, `plan` compares `cosid.segment.distributor.type` with `--from` and
  `cosid.machine.distributor.type` with `--from` or `--machine-from`; when 4.x kept them apart it also wants
  `--machine-to`, the 5.0 store of `cosid.machine.leased` that gets the slots.
- **`config` continues the migrated keys.** It names the generators as the plan did (`--rename`, the share) and fails
  unless each segment or periodic segment generator has its key in `apply-result.json`; a generator 4.x never issued
  from is named with `--allow-new`. The slot `bits` and `tolerance` come from the result.
- **`config` points at the stores `apply` wrote to** (R2-mig-01): `cosid.stores` takes the type of the result's `target`
  (and `machineTarget`), the JDBC table options, the Mongo `database`, Redis `cluster` and the ZooKeeper connect string,
  never a password; a migration to another type is reported, with the client the application then needs. Each
  migrated plain segment gets `initial-offset`, its migrated next value, so that a 5.0 store without the migrated keys
  would still start past every 4.x id. The 4.x store options become their 5.0 ones (`wait-replicas: N` → `wait: N`,
  `fetch-plan` → `fetchPlan`, `write-concern` → `writeConcern`, the Curator retry), and a 4.x snowflake friendly
  converter keeps its unpadded text (`pad-start: false`).
- **Credentials.** `plan.json` keeps no password: the password of a URL's userinfo and `password=` / `pwd=` parameters
  are removed, so give them again with `--from-option password=...` (MongoDB takes `user` / `password` /
  `authSource` options too). The account option is `user`, or `username` as the 5.0 JDBC store names it.
- W is taken from the later of the source and target store clocks.

`apply` refuses when the 5.0 namespace has a live slot lease (5.0 runs) or other slot parameters, and, given
`--layout-config`, checks M3 again with the real W.

### A segment counter several services share

In 4.x, services that write one table take their ids from one counter: the same segment name in the same namespace, set
with `cosid.segment.provider.<name>.namespace` (or `cosid.segment.share.namespace`), whatever their own
`cosid.namespace`. A 5.0 segment has no namespace of its own: its key is `{cosid.namespace}/{name}`. Migrated with each
service, `shared.order` would become `svc-a/order` and `svc-b/order`, two counters that issue the same ids: grouped
segments from the next period on, plain ones at once without the seal (which sets them `2^40` apart). No store tells who
else takes ids from a counter, so the operator does:

- `plan` warns about each namespace other than `cosid.namespace` that keeps segments of the service, with the 4.x keys and
  where 5.0 would count them.
- `apply` refuses, before the quiet period and before it writes anything, unless `--confirm-exclusive <4.x namespace>`
  names each of them. It says that no other service takes ids from the segments this configuration keeps there. The one
  exception is a service of the same `cosid.namespace` that `config` converts with this very `apply-result.json`: plan and
  apply once, then run `config` for each of them. A plan for each can split the counter there too: the 4.x share is
  `default` for one service and `segment-share` for one whose snowflake share is enabled. The definitions count, with or
  without a key in the store. A namespace that keeps no segments of the service is refused, and so is a definition of
  `--layout-config` that the plan does not have, confirmed or not: `apply` would not migrate it, so plan again.
- `config` writes nothing unless the result records the confirmation or `config` gets the option too, as it needs with a
  result before 5.1.2. The output says, per segment, that its counter is now `{cosid.namespace}/{name}` and rests on it.
  Even then the result must have that very 4.x counter, not only a 5.0 key of its name, unless `--allow-new` names the
  generator.
- `verify` warns when the result lacks the record: check the 4.x configuration of every other service for the same segment
  names in that namespace. Where one has them, both services can have issued the same ids since they moved to 5.0, unless
  `config` converted both with this result.

**When the counter is shared**, migrate its namespace once on its own, and take every id from that one 5.0 namespace:

1. Stop every 4.x service that takes ids from it.
2. Write a 4.x configuration of the shared namespace, `shared.yaml`: `cosid.namespace: shared`, `cosid.segment.distributor` as
   the services have it, and every segment any of them keeps there (`namespace: shared` on them may stay), with
   `cosid.segment.share.enabled: false` unless the share is one of them. If `shared` is the `cosid.namespace` of one of the
   services, that is its own configuration with the missing definitions added. If machine ids are distributed in it too
   (`cosid.generator.namespace`, a snowflake's), its slots follow the configuration of a service that does so: `plan` and
   `apply` take that one as `--layout-config`, with `plan --slot-offset 0`, as above, and its segments go along. Add the
   missing definitions there too, each with `namespace: shared`: `plan` reads the group keys of a segment with the
   `group.pattern` of its definition, or of `--group-pattern`.
3. Run `plan --namespace shared --layout-config shared.yaml`, `apply`, `verify` and `config --input shared.yaml`: `shared.order`
   becomes `shared/order`, nothing is split and nothing is to be confirmed. The output is a 5.0 configuration with
   `cosid.namespace: shared`.
4. Take those definitions out of the 4.x configuration of each service and migrate what is left as usual. Take the share
   out with `cosid.segment.share.enabled: false`: 4.x enables it by default, so deleting its block is not enough, and
   `config` then asks for a generator `default`, which `--allow-new` must not name here. The seal has moved the 4.x counter
   up by `2^40`, which no other migration reads now; a configuration that still has the definitions is still refused.
5. In 5.0, take the ids from the generators of step 3 on `cosid.namespace: shared`. Any number of runtimes may run on it, they
   count together: applications whose `cosid.namespace` is `shared`; or, in a service with generators of its own, a second
   `CosIdRuntime` that its code starts (kept out of the Spring beans, which expect one); or one application that issues for
   the others, such as [cosid-server](../server/README.md) with `cosid.server.ids.enabled=true`.

`OwnSegmentNamespaceTest` runs both ways on H2.

## Tests

The tests write real 4.x data with the released 4.1.1 jars: `src/test/legacy4x` is a source set compiled against them
alone and loaded in a class loader of its own (4.x and 5.0 share the package `me.ahoo.cosid`). Each scenario
(`MigrationScenarioTest`) migrates segments, grouped segments of the current and past periods and machine ids, issues
ids with a 5.0 `CosIdRuntime` and asserts M1–M3; leaves a 4.x instance running (the quiet period aborts `apply`; with
the check off, the seal keeps its ranges away); and interrupts `apply` before and after the seal. H2 (over TCP) and
ZooKeeper (curator-test) always run, Redis and MongoDB in Testcontainers when Docker is available; the cross-type cases
are ZooKeeper → H2, Redis → H2 and MongoDB → ZooKeeper. `config` has goldens under `src/test/resources/config`
(`-Pcosid.migration.updateGoldens=true` rewrites them; each case has the `apply-result.json` of its keys), and `ConfigBindingTest` binds each golden through Spring Boot's
YAML loader and `Binder` into the `CosIdProperties` of `spring/autoconfigure` and maps it with `CosIdSpecs.toSpec`;
`ConfigRuntimeTest` starts a 5.0 `CosIdRuntime` from `config`'s output after a migration (ZooKeeper → H2, tables and a
snowflake namespace of their own) and issues past every 4.x id. That
edge is test scope only (`DependencyRules.TEST_EDGES`); `checkNoSpring` fails the build if the fat jar carries Spring.
