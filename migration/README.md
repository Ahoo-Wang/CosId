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
   A file with documents for some Spring profiles needs `--profile`, here and on `apply` and `config`:
   [profiles](#profiles).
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
   `not-before: W`. `--zone` is the time zone the 4.x servers ran in, for what the configuration names no zone for: grouped
   segments, friendly text. By default it is the zone of the machine `config` runs on, which the report says.
6. **Start 5.0.** The first time-based id waits until the clock passes W, at most about `sourceSkew`.
7. Later, as an offline maintenance step **with every 5.0 instance stopped** (a store must never see a key's node
   deleted while it uses the key), physically remove sealed period keys of past periods (D23):
   `java -jar cosid-migration.jar purge --to jdbc:... --namespace shop --before 20250101 --dry-run`, then with
   `--confirm-stopped` instead of `--dry-run`.

**Rollback** to 4.x, after stopping every 5.0 instance:

- **Sealed segments (existing keys only)**: `apply` seals only the 4.x keys that existed in the 4.x store when it ran
  (recorded in `apply-result.json`). Those sealed keys are safe as-is while 5.0 reserved fewer than `2^40` ids on each,
  because the seal moved their 4.x values `2^40` up.
- **New segment keys opened by 5.0 after `apply` (sealed or not)**: **sealing does not protect keys that did not exist
  in the 4.x store at `apply` time** — such as new periods opened by a periodic segment while 5.0 ran (a new day, month,
  or year), or newly created plain segments (`--allow-new`). Starting 4.x as-is auto-initializes each missing counter at
  its configured offset (`0` by default) and reissues ids 5.0 already issued (with `config` keeping the 4.x grouped text
  format, the string ids collide directly). Before starting 4.x, initialize each matching 4.x counter (formatting periodic
  keys as `{ns}.{name}@{groupKey}` with the 4.x `group.pattern`) to at least the 5.0 `next` value (or `next + sealGap`):
  - JDBC: `insert into cosid (name, last_max_id, last_fetch_time) values ('shop.order@20261225', <next>, 0);`
  - Redis: `SET "cosid:{shop.order@20261225}.adder" <next>`
  - MongoDB: `db.cosid.insertOne({_id: "shop.order@20261225", lastMaxId: NumberLong("<next>"), lastFetchTime: NumberLong("0")})`
  - ZooKeeper: create `/cosid/shop.order@20261225` with the 8-byte big-endian value via a ZooKeeper client (Curator `create().creatingParentsIfNeeded().forPath(...)`) while every 4.x and 5.0 instance is stopped.
- **Unsealed segments (`--no-seal-source`)**: **4.x would issue again what 5.0 issued from `lastMaxId + 1`**. Before
  starting 4.x, move each migrated 4.x value above everything 5.0 reserved on the key (add the seal gap by hand; the
  per-backend commands are in the migration guide, "Rollback"), and initialize any new 5.0 keys as above.
- **Time-based ids**: wait until the last 5.0 ceiling has passed (the lease `ttl` plus `tolerance`, 31s by default)
  before starting 4.x again.
- **Friendly `CosIdGenerator` zone**: where a friendly CosIdGenerator ran in 5.0 in another zone than 4.x wrote in, a
  fixed offset as `config` writes it or the zone of other servers (`--zone`), set `cosid.generator.zone-id` of every 4.x
  server to that one too (`"+02:00"` in YAML, without the quotes in `.properties`): in its own zone 4.x is behind the
  texts 5.0 wrote whenever that zone is at a smaller offset (by an hour in winter, for most; by hours for servers further
  west), and would write them again. Or wait that difference in addition.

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
period, past ones included. A group key must be a 5.0 preset (`yyyy`, `yyyyMM`, `yyyyMMdd`) of a year from 2013 to 2099
(`2612` is December 2026 in `yyMM`, not the year 2612; no `yyMM`, `yyMMdd` or `yyMMddHH` key reads as a preset of those
years), or its 4.x pattern is named (`group.pattern` of `--layout-config`, or `--group-pattern name=yyyy-MM-dd`), whatever
the year, and the key is reformatted to the preset of the granularity it holds (quoted text such as `yyyy'-period'` is no field). 4.x formatted the text of a pattern, such as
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
| `layouts` | 5.0 generator → the 4.x layout that `apply`, or else `plan`, checked (M3): `config` warns about another one; missing in results before 5.1.2 |
| `warnings[]` | everything else to read |

## Commands

```bash
plan    --from <4.x> --to <5.0> --namespace <ns> [--output plan.json] [--layout-config <4.x yaml|properties>]
        [--machine-from <4.x machine store>] [--machine-to <5.0 slot store>]
        [--target-config <5.0 yaml>] [--slot-bits 10] [--tolerance 1s] [--source-skew 10s]
        [--rename old=new]... [--group-pattern generator=pattern]... [--group-locale tag] [--profile <name>]...
        [--from-option k=v]... [--to-option k=v]...
apply   --plan plan.json --confirm-stopped [--observe 2m] [--gap 0] [--source-skew 10s] [--no-seal-source]
        [--seal-gap 1099511627776] [--result apply-result.json] [--layout-config ..] [--target-config ..]
        [--allow-unmigrated <4.x key>]... [--confirm-exclusive <4.x namespace>]... [--profile <name>]... [options]
verify  --plan plan.json --result apply-result.json [options]
config  --input application.yaml --result apply-result.json --output application-5.yaml [--zone <zone>] [--allow-new <generator>]...
        [--confirm-exclusive <4.x namespace>]... [--profile <name>]...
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
  With friendly text the sharing services also need the same `zone`: `config` writes it per service, from its own `zone-id`
  or `--zone`, and nothing checks it; a slot that passes to a service whose zone is behind can repeat ids.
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
  unless each segment or periodic segment generator has its key in `apply-result.json`, a periodic one a key of its own
  period (4, 6 or 8 digits); a generator 4.x never issued from is named with `--allow-new`. Keys of its name but of another
  period say that their pattern was read wrongly: plan and apply again. `verify` reports a key that this version reads
  otherwise than the result has it, as a `yyMM` key that a tool before 5.1.2 took for a year. The slot `bits` and
  `tolerance` come from the result, and so do the layouts `config` compares with: it warns about a configuration with another
  epoch or other bits than `plan` and `apply` checked. Read with other profiles it is wrong; that of another service of the
  namespace, with a layout of its own, is right: go on with the one result, a second `apply` can split a counter they share.
- **The period is the pattern's.** 4.x counts once per group key, so `group.by: year_month_day` with the pattern `yyyyMM`
  counts per month: `config` writes `period: YEAR_MONTH`, the report says so, and the text ids stay as 4.x wrote them. A
  pattern whose keys do not change just when the year, the month or the day does (no year in it, weeks, quarters, no date
  field at all), or whose keys mean another day or month in another locale (`YYYY-'W'ww-e`, since weeks begin on Sunday or
  Monday; `yyyyMMMMM`, the first letter of the month), or one finer than `group.by`, which 4.x cannot write, has no 5.0
  period: `config` writes nothing, `plan` warns. Neither has `YYYYMMdd`, the week's year taken for the calendar's, but
  `yyyyMMdd` in a copy of the file, given to `plan`, `apply` and `config`, goes on after every key 4.x wrote; not in the week
  of New Year, while 4.x writes the other year.
- **Friendly text of a zone that sets its clocks back.** It has no offset, so two ids can get the same text in the hour
  that comes twice. The text is all a CosIdGenerator id is, and 5.0 refuses to start with such a zone: `config` writes the
  largest offset the zone has from now on (`Europe/Berlin` becomes `+02:00`, `America/New_York` `-04:00`) and reports it.
  Local digits then only move forward at the switch, so no new text is one 4.x wrote; with UTC for a zone east of it they
  would move back. So they do in the wrong zone: without `cosid.generator.zone-id` 4.x wrote in the zone of its servers, and
  the report names the one `config` took for it (`--zone`). In winter the text shows a time ahead of the wall clock, and a
  4.x text written in winter decodes to one as much too early. A snowflake keeps its zone, since its numeric id is unique,
  and the report says that texts can repeat. A zone whose clocks never go back again stays.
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

### Profiles

A configuration file can hold several documents (after `---`, or `#---` / `!---` in `.properties`), and one with
`spring.config.activate.on-profile` (or the older `spring.profiles`) applies with some profiles only. No file tells which
profiles production runs with, and a document of another one can carry a static machine id, an epoch or a namespace that
makes ids repeat. So the operator names them, on `plan`, `apply` and `config` alike, for `--layout-config`,
`--target-config` and `--input`:

- `--profile <name>`, repeated for each profile that is active in one 4.x process at the same time; `--profile default` when
  production names none (Spring then takes the `spring.profiles.active` of the file, or else its `spring.profiles.default`,
  or else the profile `default`). The documents that match are merged in file order, later ones win, as Spring Boot does it:
  expressions with `!`, `&`, `|` and parentheses, lists, and the `spring.profiles.include` and `spring.profiles.group` of the
  file count. The report lists the documents merged and left out, and a named profile no document mentions.
- Deployments that run with different profiles (one with `eu`, one with `us`) are never named together: the last document
  would win, and all of them would get its static machine id. The report warns when documents of two profiles set a
  `cosid.*` key to different values, but not when only one of them overrides the base document. Run `config` once per deployment, with its own
  `--profile` and `--output`. One `plan` and `apply` serve them all while their namespace, stores and group patterns are the
  same. Their layouts may differ: each keeps its own, and `config` warns about it.
- Without `--profile`, a conditional document that sets a `cosid.*` key is refused, with its expression. One that sets none
  is ignored.
- `spring.config.activate.on-cloud-platform`, or a placeholder in `on-profile` (`${..}`, or `@..@`, which Maven fills in when
  it builds the jar), cannot be decided here: such a document is refused when it sets a `cosid.*` key and its profiles do
  not already leave it out. Pass a copy of the file that keeps the documents that apply in production, without the condition,
  and leaves out the others. So is a document with `on-cloud-platform` that sets `spring.profiles.*` while others set
  `cosid.*` keys for some profiles.
- Nor can a placeholder in the profiles the file itself activates, such as `spring.profiles.active: ${STAGE:prod}`: while a
  document sets `cosid.*` keys for some profiles, the file is refused. Name the profiles of production instead of
  `default`. Where it names none, or the placeholder is in `spring.profiles.include` or `spring.profiles.group`, pass a copy
  of the file with the value written out; for `@..@` that is the file in the built jar.
- Only the file given is read: neither `application-<profile>.yaml` next to it nor `spring.config.import`. Where those set
  `cosid.*` keys, write one file with the values production has.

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
