# cosid-migration

The offline 4.x → 5.0 migration tool ([09-migration.md](../docs/architecture/09-migration.md)), the only bridge
between the two versions (D1). It is an executable fat jar, not published as a library:

```bash
./gradlew :migration:shadowJar          # migration/build/libs/cosid-migration.jar, Java 21
java -jar cosid-migration.jar --help
```

It reads the 4.x store formats directly (read-only except for sealing) and writes the 5.0 `store/*` schemas through a
narrow admin path that only ever raises `next` and `next_floor` (`max(current, planned)`), so every command is
idempotent. Source and target may use different store types (for example Redis → JDBC or MongoDB → ZooKeeper).

The single hard invariant: **IDs issued after migration never collide with IDs 4.x issued** (09 §1):

| # | Constraint | Mechanism |
|---|---|---|
| M1 | Segments: 5.0's first range lies past everything 4.x reserved | `next = lastMaxId + 1 + gap` per key |
| M2 | Time-based IDs: 5.0's first timestamp lies after every 4.x timestamp | Every slot in the namespace gets `next_floor = W` |
| M3 | 5.0 and 4.x time-based IDs never overlap in the same column | 4.x layouts and epochs are preserved (D16); `plan` and `apply` validate custom layouts |

`W = max(T_apply, T4 + 1s) + sourceSkew`, where `T_apply` is the latest store clock across source and target when
`apply` writes, `T4` is the largest timestamp in 4.x machine records, and `sourceSkew` (`10s` default) is the clock
skew 4.x allowed.

## Operator runbook

1. **Stop every 4.x instance of the namespace**, including segment-only services and Manual / StatefulSet instances that
   leave no machine records behind. 4.x and 5.0 never share a namespace.
2. **Plan** (read-only on both stores) with `--layout-config` so layouts (M3), group patterns, separate machine stores,
   and the `__share__` segment are known:
   ```bash
   java -jar cosid-migration.jar plan --from redis://redis-4x:6379 --to jdbc:mysql://db/cosid --to-option user=cosid \
     --namespace shop --layout-config application.yaml
   ```
   Review the report: mapped keys, `NOT MIGRATED` keys and reasons, the `W` estimate, layout checks, and warnings. Fix
   any flagged issues (`--rename`, `--group-pattern`, `--group-locale`, `--slot-bits`, `--tolerance`) and re-run `plan`.
   - Files with Spring profile documents need `--profile` on `plan`, `apply`, and `config` (see [Profiles](#profiles)).
   - Segments in a 4.x namespace of their own require a decision before `apply` (see
     [A segment counter several services share](#a-segment-counter-several-services-share)).
   - Passwords go in `--from-option password=...` / `--to-option password=...` (and `--machine-from-option` /
     `--machine-to-option`) or in environment variables `COSID_MIGRATION_FROM_PASSWORD`, `COSID_MIGRATION_TO_PASSWORD`,
     `COSID_MIGRATION_MACHINE_FROM_PASSWORD`, `COSID_MIGRATION_MACHINE_TO_PASSWORD` on every command; secrets are never
     written to `plan.json`.
3. **Apply**:
   ```bash
   java -jar cosid-migration.jar apply --plan plan.json --confirm-stopped --layout-config application.yaml
   ```
   `apply` watches the 4.x store for `--observe` (`2m` default) and aborts if anything changes (meaning a 4.x instance
   is still running). It then seals each 4.x segment (`+ 2^40` by default), raises each 5.0 range key, and prepares the
   5.0 slots with `next_floor = W`. If interrupted mid-run, run it again: each completed seal is recorded atomically in
   a sibling `<result>.seals.json` checkpoint (tied to `planSha256` and `namespace`) so reruns skip only segments that
   were already sealed, and target values only ever increase.
4. **Verify**:
   ```bash
   java -jar cosid-migration.jar verify --plan plan.json --result apply-result.json
   ```
   Re-reads both stores, verifies M1–M3, verifies no 4.x segment or machine record advanced after the seal, and checks
   that no unmigrated 4.x key appeared after `apply`. Exit code `1` reports any problem; remains valid after 5.0 starts.
5. **Convert the configuration**:
   ```bash
   java -jar cosid-migration.jar config --input application.yaml --result apply-result.json \
     --output application-5.yaml --zone Asia/Shanghai
   ```
   Review every comment at the top of the generated YAML. Static slots receive `not-before: W`. `--zone` specifies the
   time zone the 4.x servers ran in for settings with no explicit zone (grouped segments, friendly text); it defaults to
   this machine's zone and is printed in the report.
6. **Start 5.0.** The first time-based ID waits until the clock passes `W` (at most about `sourceSkew`).
7. **Later (offline maintenance, every 5.0 instance stopped):** physically delete sealed keys of past periods (D23; a
   running store must never see a live key's node or row deleted):
   ```bash
   java -jar cosid-migration.jar purge --to jdbc:... --namespace shop --before 20250101 --dry-run
   java -jar cosid-migration.jar purge --to jdbc:... --namespace shop --before 20250101 --confirm-stopped
   ```
   `purge` matches only sealed period keys of the same period length as `--before` (`yyyy`, `yyyyMM`, or `yyyyMMdd`)
   strictly earlier than `--before`; unsealed keys are kept and reported. Without `--dry-run`, `purge` aborts if
   `--confirm-stopped` is omitted or if the 5.0 namespace still has live slot leases.

### Rollback

Stop every 5.0 instance of the namespace first:

- **Sealed segments (existing keys only):** `apply` seals only the 4.x keys that existed in the 4.x store when it ran
  (recorded in `apply-result.json`). Those sealed keys are safe to reuse in 4.x as-is while 5.0 reserved fewer than
  `2^40` IDs on each, because sealing moved their 4.x values up by `2^40`.
- **New segment keys opened by 5.0 after `apply` (sealed or not):** **sealing does not protect keys that did not exist
  in the 4.x store at `apply` time** — such as new periods opened by a periodic segment while 5.0 ran (a new day, month,
  or year), or newly created plain segments (`--allow-new`). Starting 4.x as-is auto-initializes each missing counter at
  its configured offset (`0` by default) and reissues IDs 5.0 already issued (since `config` preserves the 4.x grouped
  text format, string IDs collide directly). Before starting 4.x, initialize each matching 4.x counter (formatting
  periodic keys as `{ns}.{name}@{groupKey}` with the 4.x `group.pattern`) to at least the 5.0 `next` value (or
  `next + sealGap`):
  - JDBC: `insert into cosid (name, last_max_id, last_fetch_time) values ('shop.order@20261225', <next>, 0);`
  - Redis: `SET "cosid:{shop.order@20261225}.adder" <next>`
  - MongoDB: `db.cosid.insertOne({_id: "shop.order@20261225", lastMaxId: NumberLong("<next>"), lastFetchTime: NumberLong("0")})`
  - ZooKeeper: create `/cosid/shop.order@20261225` with the 8-byte big-endian value via a ZooKeeper client (Curator
    `create().creatingParentsIfNeeded().forPath(...)`) while every 4.x and 5.0 instance is stopped.
- **Unsealed segments (`--no-seal-source`):** **4.x would reissue what 5.0 issued from `lastMaxId + 1`**. Before
  starting 4.x, advance every migrated 4.x counter above everything 5.0 reserved on that key (for example add `2^40` by
  hand; see the migration guide's "Rollback" section for per-backend commands), and initialize any new 5.0 keys as above.
- **Time-based IDs:** wait until the last 5.0 ceiling has passed (lease `ttl + tolerance`, `31s` by default) before
  starting 4.x again.
- **Friendly `CosIdGenerator` zone:** if 5.0 ran in a different zone than 4.x wrote in (a fixed offset written by
  `config` or another server's zone via `--zone`), set `cosid.generator.zone-id` on every 4.x server to that same zone
  (`"+02:00"` quoted in YAML, unquoted in `.properties`), or wait the offset difference in addition to the ceiling;
  otherwise 4.x falls behind 5.0's texts whenever its zone has a smaller offset (e.g., winter or western servers) and
  repeats IDs.

**A forgotten 4.x instance** after `apply --observe 0`: sealing keeps its new ranges `2^40` above 5.0's, and `verify`
flags the segment as grown. Sealing cannot protect time-based IDs or new period keys created after the second snapshot,
which is why stopping all 4.x instances and keeping the quiet period on remain mandatory.

## Stores

| Location | 4.x data read | 5.0 data written |
|---|---|---|
| `jdbc:<url>`, options `user`/`username`, `password` | `cosid(name = '{ns}.{name}', last_max_id)`, `cosid_machine` (`segmentTable`, `machineTable`) | `cosid_range`, `cosid_slot`, `cosid_namespace` (`rangeTable`, `slotTable`, `namespaceTable`, `initSchema=true`, `dialect`) |
| `redis://` / `rediss://`, options `user`/`username`, `password`, `cluster=true` | `cosid:{ns.name}.adder`; `cosid:{ns}:itc_idx`, `:revert`, `:adder`, `:stable`, `:lease` | `cosid:{key}`, `cosid:{key}:sealed`; `cosid:{ns}:meta`, `:slot`, `:free`, `:live` (`slot-row.lua` format) |
| `mongodb://` / `mongodb+srv://`, options `user`/`username`, `password`, `database` (`cosid_db`), `authSource` | `cosid {_id: '{ns}.{name}', lastMaxId}`, `cosid_machine` | `cosid_range`, `cosid_namespace`, `cosid_slot` (+ indexes) |
| `zookeeper://host:port[,host:port][/chroot]` | `/cosid/{ns}.{name}` (8-byte big-endian counter), `/cosid/{ns}/__itc_idx`, `__revert`, `__counter`, `__stable` | `/cosid/range/{key}`, `/cosid/slot/{ns}` and slot nodes |

Store options are validated with the same rules as 5.0 stores: case, `-`, and `_` are ignored (`range-table` equals
`rangeTable`), and unknown options are refused so a misspelled table or database name cannot silently target defaults.

**Redis replicated writes (`WAIT 1`):** when the written primary has connected replicas (`connected_slaves > 0`), every
write (4.x seal, 5.0 raise, slot preparation) runs on the connection to that key's primary (including slot-primary
routing in Redis Cluster) followed by `WAIT 1` with a `5s` timeout. If no replica acknowledges within `5s`, or if the
physical connection drops during the write or `WAIT` (since `WAIT` only tracks writes on its own connection), the step
aborts. Verify Redis replication and rerun `apply`: raises and slot preparations are idempotent, and a failed seal is
retried (moving that segment's first 5.0 ID up by one more seal gap if the earlier write succeeded). Primaries with no
connected replicas are not waited on.

**Key mapping (09 §4.1):** `{ns}.{name}` → `{ns}/{name}`; grouped `{ns}.{name}@{groupKey}` → `{ns}/{name}/{period}`,
migrating every period including past ones. Without a pattern, only 5.0 presets (`yyyy`, `yyyyMM`, `yyyyMMdd`) with
years in `2013`–`2099` are recognized (`2612` is `yyMM` December 2026, not year 2612; no `yyMM`, `yyMMdd`, or `yyMMddHH`
key collides with those years). With a pattern (`group.pattern` in `--layout-config` or `--group-pattern`), any year is
accepted and reformatted to the preset of its granularity (quoted literals like `yyyy'-period'` are not date fields).
For patterns with locale-sensitive text such as `MMM`, pass `--group-locale` (e.g. `fr-FR`, matching the 4.x JVM's
default format locale; defaults to `Locale.ROOT` and is saved in `plan.json` for `apply`). `__share__` maps to
`default` (or `segment-share` when the 4.x snowflake share is also enabled; `--rename` overrides). Names containing `/`
cannot map and are listed as `NOT MIGRATED`.

## `plan.json`

| Field | Meaning |
|---|---|
| `format` | `cosid-migration-plan/1` |
| `createdAt` | ISO-8601 timestamp |
| `namespace` | Namespace (identical in 4.x and 5.0) |
| `source`, `target` | `{type, url, options}` with passwords redacted |
| `machineSource`, `machineTarget` | Separate 4.x machine store / 5.0 slot store (`--machine-from`, `--machine-to`), redacted; `null` when shared with `source` / `target` |
| `extraNamespaces` | 4.x namespaces other than `namespace` referenced by definitions, mapped to 4.x segment names |
| `slots` | `{bits, limit, toleranceMillis, slotOffset}` (`--slot-bits` defaults to 4.x `machine-bit` / 10; `--tolerance` `1s`; `--slot-offset` `0` except rolling shared namespaces) |
| `renames` | 4.x name → 5.0 generator name |
| `groupPatterns` | 5.0 generator → 4.x group key pattern |
| `segments[]` | `{sourceNamespace, sourceName, generator, period, targetKey, lastMaxId, next, targetNext}` (`next = lastMaxId + 1` before `--gap`; `targetNext` existing target value) |
| `unrecognized[]` | Unmapped keys with reasons |
| `machines` | `{records, maxTimestamp (T4), targetNow, sourceSkewMillis, estimatedW, maxMachineId}` |
| `layouts[]` | `{generator, source, target, ok, reason}` (M3 check per time-based generator) |
| `warnings[]` | Operator warnings and config-document notes |
| `shared` | Present when planning a standalone shared machine namespace: `{maxMachineId, recommendedOffset, nodeBits, rolling, legacyCap, headroom, guaranteed}` |
| `generatorNamespace`, `machineNamespaces` | Target metadata `{namespace, limit, toleranceMillis, slotOffset}` for the service's own-namespace time-based generators (`machineNamespaces` keyed by 5.0 machine name; `generatorNamespace` is its `generator` entry) |
| `groupLocale` | BCP-47 language tag from `--group-locale`; `null` for `Locale.ROOT` |

## `apply-result.json`

| Field | Meaning |
|---|---|
| `format` | `cosid-migration-result/1` |
| `planSha256` | SHA-256 of the applied `plan.json` (checked by `verify` and sibling `.seals.json`) |
| `namespace`, `source`, `target`, `machineTarget` | As in the plan (redacted) |
| `renames`, `allowedUnmigrated` | Plan renames and `--allow-unmigrated` keys |
| `appliedAt` | `T_apply` (latest store clock across target, slot target, and source), epoch milliseconds |
| `sourceMaxTimestamp` | `T4` |
| `sourceSkewMillis`, `gap`, `sealed`, `sealGap`, `observedMillis` | Effective `apply` options and observed quiet-period duration |
| `w`, `notBefore` | `W` in epoch milliseconds and ISO-8601 (`cosid.machine.static.not-before`) |
| `slots` | `{bits, limit, toleranceMillis, slotOffset}` |
| `segments[]` | `{sourceNamespace, sourceName, targetKey, lastMaxId, next, targetNext, sealedAt}` |
| `shared` | Plan's `shared` metadata when preparing a shared namespace; `null` otherwise |
| `generatorNamespace`, `machineNamespaces` | Prepared target metadata for own-namespace time-based generators, used by `config` to write `cosid.machines.<machine>` |
| `confirmedExclusive[]` | 4.x segment namespaces confirmed via `--confirm-exclusive` (`null` in results before 5.1.2) |
| `layouts` | 5.0 generator → 4.x layout string checked by `apply` (or `plan`); `config` warns on mismatches (`null` in results before 5.1.2) |
| `warnings[]` | Operator warnings |

## Commands

```bash
plan    --from <4.x> --to <5.0> --namespace <ns> [--output plan.json] [--layout-config <4.x yaml|properties>]
        [--machine-from <4.x machine store>] [--machine-to <5.0 slot store>]
        [--target-config <5.0 yaml>] [--slot-bits 10] [--tolerance 1s] [--source-skew 10s] [--slot-offset <n>]
        [--rename old=new]... [--group-pattern generator=pattern]... [--group-locale tag] [--profile <name>]...
        [--from-option k=v]... [--to-option k=v]... [--machine-from-option k=v]... [--machine-to-option k=v]...
apply   --plan plan.json --confirm-stopped [--observe 2m] [--gap 0] [--source-skew 10s] [--no-seal-source]
        [--seal-gap 1099511627776] [--result apply-result.json] [--layout-config ..] [--target-config ..]
        [--allow-unmigrated <4.x key>]... [--confirm-exclusive <4.x namespace>]... [--profile <name>]...
        [--from-option k=v]... [--to-option k=v]... [--machine-from-option k=v]... [--machine-to-option k=v]...
verify  --plan plan.json --result apply-result.json
        [--from-option k=v]... [--to-option k=v]... [--machine-from-option k=v]... [--machine-to-option k=v]...
config  --input application.yaml [--result apply-result.json] --output application-5.yaml [--zone <zone>]
        [--allow-new <generator>]... [--confirm-exclusive <4.x namespace>]... [--profile <name>]...
purge   --to <5.0> --namespace <ns> --before <period> (--confirm-stopped | --dry-run) [--to-option k=v]...
```

Exit codes: `0` success, `1` check failed or command aborted, `2` usage / argument error.

### Safety guards

- **Namespaces of their own:** a 4.x definition with `namespace: other` stores keys as `other.{name}` (and a snowflake
  distributes machine IDs in `other`). With `--layout-config`, `plan` reads those namespaces too and distinguishes
  `shop.v2.order` of namespace `shop.v2` from a segment `v2.order` of `shop`. Because 5.0 counts segments in
  `{cosid.namespace}/{name}` only, `apply` and `config` refuse own-namespace segments without `--confirm-exclusive other`
  ([below](#a-segment-counter-several-services-share)).
- **Shared `cosid.generator.namespace` (D37):** migrate the shared namespace **once**, before any service:
  `plan --namespace <shared> --layout-config <service.yaml>` reads the maximum 4.x machine ID `M`, places 5.0 slots at
  the top of the node space (`2^node-bits - 2^bits`, e.g. `2^20 - 1024`) by default (`--slot-offset` overrides, requiring
  `offset > M` and `offset + 2^bits <= 2^node-bits`), and reports `headroom = offset - (M + 1)` (upgraded to `LOW HEADROOM`
  below `2^bits`). Because 4.x's hard cap is `2^(cosid.generator.machine-bit)`, keeping 4.x bit widths yields
  `guaranteed: false`: 4.x must stay below `slotOffset` while services migrate rolling (`apply` needs no
  `--confirm-stopped` and skips `--observe`; `verify` fails if 4.x reaches `>= slotOffset`). `--slot-offset 0` migrates
  at once with every sharing service stopped. Each service's `apply` refuses until the shared namespace is prepared as
  planned, and `config` emits `cosid.machines.generator` + `machine: generator`. For friendly text, every sharing
  service must also use the same `zone`. When `CosIdGenerator` is disabled, its namespace records still enter `T4` and
  the quiet period.
- **Snowflake in a namespace of its own:** migrated the same way once before each service; slot bits default to its
  `machine-bit` (the minimum across snowflakes sharing that namespace), so the default offset is `0` (stop-the-world;
  lowering `--slot-bits` leaves room for `--slot-offset`). `config` writes `cosid.machines.<sanitized-namespace>` and
  `machine: <name>` (or `${COSID_<NAME>_SLOT}` if static).
- **`CosIdGenerator` layout bounds:** `config` preserves `timestamp-bit`, `machine-bit`, `sequence-bit`,
  `sequence-reset-threshold` (clamping values past the sequence max), and friendly `pad-start`. Both `plan` and `config`
  refuse layouts where `timestamp-bit + sequence-bit > 63` or where `timestamp-bit + machine-bit + sequence-bit <= 63`.
- **The share (`__share__`):** maps to `default`, or `segment-share` when the 4.x snowflake share is also enabled.
  `plan` refuses `__share__` without `--layout-config` or `--rename __share__=<generator>`.
- **Unmapped keys:** `apply` aborts unless each `NOT MIGRATED` key is explicitly allowed with
  `--allow-unmigrated <ns>.<name>`; `verify` reports any 4.x key absent from `apply-result.json`.
- **Separate 4.x stores:** with `--layout-config`, `plan` verifies `cosid.segment.distributor.type` against `--from` and
  `cosid.machine.distributor.type` against `--from` / `--machine-from`, requiring `--machine-to` when split.
- **Configuration fidelity (`config`):**
  - Every segment and periodic-segment generator must continue a key in `apply-result.json` (periodic generators need a
    key of their own 4-, 6-, or 8-digit period length), unless allowed with `--allow-new <generator>`.
  - `to-string` with `pad-start: true` and `char-size < 19` is refused (no equivalent 5.0 codec).
  - Dotted generator/machine/store names are written bracketed (`"[orders.Order]"`) in output YAML; unbracketed dotted
    YAML keys under maps are ignored and reported.
  - When a store's `timeout` exceeds the default `3s` `reserve-timeout`, `config` raises each affected generator's
    `reserve-timeout` to match and reports it.
  - `config` points `cosid.stores` at the stores `apply` actually wrote (`target` / `machineTarget`), carries over table
    names, Mongo `database`, Redis `cluster`, ZooKeeper `connectString`, and compatible 4.x store options
    (`wait-replicas` → `wait`, `fetch-plan` → `fetchPlan`, `write-concern` → `writeConcern`, Curator retry), writes
    migrated `initial-offset` on plain segments, and keeps 4.x snowflake friendly `pad-start: false`.
  - `config` warns when input layouts differ from `apply-result.json`'s checked `layouts`.
- **Period follows `group.pattern`, not `group.by`:** `group.by: year_month_day` with `pattern: yyyyMM` counts per month
  (`period: YEAR_MONTH`). Patterns without a matching 5.0 period (no year, weekly/quarterly, no date field),
  locale-ambiguous patterns (`YYYY-'W'ww-e`, `yyyyMMMMM`), or patterns finer than `group.by` are warned by `plan` and
  refused by `config`. For `YYYYMMdd` (week-based year mistaken for calendar year), change it to `yyyyMMdd` in a copy of
  the file passed to `plan`, `apply`, and `config` (avoid migrating during New Year week).
- **Friendly text in DST / rollback zones:** for `cosid80`, 5.0 refuses zones with future backward transitions, so
  `config` writes the zone's largest upcoming fixed offset (e.g. `Europe/Berlin` → `+02:00`, `America/New_York` →
  `-04:00`) and reports it (quoting offsets in YAML). Snowflakes keep their zone and report the potential text overlap.
- **YAML anchors, aliases, merge keys, and relaxed map-key duplicates:** `FlatConfig` refuses YAML aliases (`*name`) and
  merge keys (`<<`) because the tree model does not expand them as Spring Boot does; pass an expanded copy without
  anchors, aliases, or merge keys. Across merged multi-document files, `ConfigDocuments` refuses different relaxed
  spellings of the same map entry (e.g. `trade-id` in one document and `tradeId` in another); use one consistent
  spelling across all documents.
- **Credentials & live-lease checks:** `plan.json` strips passwords from URLs and options. `apply` refuses if the 5.0
  namespace already has live slot leases or mismatched `{limit, tolerance, slotOffset}`, and re-checks M3 at the real `W`.

### Profiles

A configuration file can contain multiple documents (separated by `---` in YAML or `#---` / `!---` in `.properties`)
with `spring.config.activate.on-profile` (or legacy `spring.profiles`) conditions. Specify active profiles on `plan`,
`apply`, and `config` for `--layout-config`, `--target-config`, and `--input`:

- Repeat `--profile <name>` for every profile active simultaneously in one production 4.x process, or pass
  `--profile default` when production specifies no profile (Spring activates `spring.profiles.active`, else
  `spring.profiles.default`, else `default`). Matching documents merge in file order (later wins), supporting `!`, `&`,
  `|`, parentheses, lists, `spring.profiles.include`, and `spring.profiles.group`.
- **Never combine profiles from separate deployments** (e.g. `eu` and `us`): the last document would win for all of
  them. Run `config` once per deployment with its own `--profile` and `--output`; one `plan` and `apply` suffice while
  namespace, stores, and group patterns match.
- Without `--profile`, any conditional document setting `cosid.*` keys is refused with its expression.
- Unresolvable conditions — `spring.config.activate.on-cloud-platform`, or `${..}` / Maven `@..@` placeholders in
  `on-profile` or active profile settings when conditional `cosid.*` documents exist — are refused. Pass explicit
  `--profile` values or a resolved copy of the file (for `@..@`, the file from the built jar).
- Cross-document relaxed duplicates of a map entry (`cosid.segment.provider`, `cosid.snowflake.provider`,
  `cosid.generators`, `cosid.stores`), such as `trade-id` in document 1 and `tradeId` in document 2, are refused; unify
  the spelling across all documents.
- YAML aliases (`*name`) and merge keys (`<<`) are refused; pass an expanded copy of the file.
- Only the specified file is read; sibling `application-<profile>.yaml` files and `spring.config.import` are not loaded.

### A segment counter several services share

In 4.x, services sharing a table share one counter via `cosid.segment.provider.<name>.namespace` (or
`cosid.segment.share.namespace`). In 5.0, segments have no namespace of their own (`{cosid.namespace}/{name}`), so
migrating per service splits `shared.order` into `svc-a/order` and `svc-b/order`, issuing duplicate IDs:

- `plan` warns on every segment namespace other than `cosid.namespace`.
- `apply` refuses (before `--observe` and before any write) unless each such namespace is confirmed with
  `--confirm-exclusive <4.x namespace>`, declaring no other service takes IDs from those counters (except services with
  the same `cosid.namespace` converted via `config` from this exact `apply-result.json`). Definitions count even if no
  key exists in the store yet; unknown namespaces and unplanned definitions in `--layout-config` are refused.
- `config` refuses unless the result records `confirmedExclusive` or `--confirm-exclusive` is passed (for pre-5.1.2
  results), and verifies the result contains the 4.x counter itself (unless `--allow-new` names the generator).
- `verify` prints a `WARNING` when a pre-5.1.2 result lacks `confirmedExclusive`: audit all other services' 4.x configs.

**When multiple services actually share the counter**, migrate that namespace once on its own:

1. Stop every 4.x service using that counter.
2. Create `shared.yaml` with `cosid.namespace: shared`, the services' `cosid.segment.distributor`, and every segment
   stored in `shared` (set `cosid.segment.share.enabled: false` unless `__share__` is one of them). If `shared` also
   distributes machine IDs (`cosid.generator.namespace` or a snowflake namespace), use a sharing service's config as
   `--layout-config` with `plan --slot-offset 0` and include every missing segment definition with `namespace: shared`.
3. Run `plan --namespace shared --layout-config shared.yaml`, `apply`, `verify`, and `config --input shared.yaml`:
   `shared.order` maps to `shared/order` with no split and no `--confirm-exclusive` needed.
4. Remove those segment definitions from each service's 4.x config (disable share explicitly via
   `cosid.segment.share.enabled: false`, because 4.x enables it by default) and migrate the remaining service config.
5. In 5.0, issue from the `cosid.namespace: shared` generators (directly in apps whose namespace is `shared`, via a
   dedicated non-Spring-managed `CosIdRuntime` in code, or centrally via [cosid-server](../server/README.md) with
   `cosid.server.ids.enabled=true`).

`OwnSegmentNamespaceTest` verifies both paths on H2.

## Tests

Tests write real 4.x data using the released 4.1.1 jars compiled in the isolated `src/test/legacy4x` source set and
loaded in a dedicated class loader. `MigrationScenarioTest` verifies M1–M3 across plain segments, grouped segments
(current and past periods), machine IDs, forgotten 4.x instances, and interrupted `apply` runs on H2 (TCP), ZooKeeper
(curator-test), Redis, and MongoDB (Testcontainers), plus cross-backend migrations (ZooKeeper → H2, Redis → H2,
MongoDB → ZooKeeper). `ConfigBindingTest` binds every golden under `src/test/resources/config`
(`-Pcosid.migration.updateGoldens=true`) through Spring Boot's YAML loader and `CosIdSpecs.toSpec`; `ConfigRuntimeTest`
starts a real 5.0 `CosIdRuntime` from `config` output; `checkNoSpring` ensures the shadow jar carries no Spring classes.
