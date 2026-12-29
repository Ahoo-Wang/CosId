# Migrating from 4.x to 5.0

CosId 5.0 keeps no backwards-compatibility code (D1): neither the Java API, the configuration, nor the store formats are
compatible with 4.x. The one bridge is the offline tool **`cosid-migration`**. It reads 4.x store data, writes 5.0 store
data so new IDs never collide with IDs 4.x issued, and converts `cosid.*` configurations.

::: danger No mixed fleets
4.x and 5.0 **never run in the same namespace**, not even for a moment. Stop every 4.x instance of the namespace before
migrating, and start 5.0 only after verification passes. This is an offline cutover, not a rolling upgrade.
:::

Simple deployments may alternatively migrate by hand during downtime without the tool: see
[Stop-the-world migration without the tool](#stop-the-world-migration-without-the-tool).

## What the tool guarantees

| # | Constraint | Mechanism |
|---|---|---|
| M1 | Segments: 5.0's first range lies past everything 4.x reserved | Per key, `next = lastMaxId + 1 + gap` |
| M2 | Time-based IDs: 5.0's first timestamp lies after every 4.x timestamp | Every slot in the namespace gets `next_floor = W` |
| M3 | 5.0 and 4.x time-based IDs never overlap in the same column | 4.x layouts and epochs are preserved (D16); `plan` and `apply` validate custom layouts |

`W = max(T_apply, T4 + 1s) + sourceSkew`, where `T_apply` is the latest store clock across source and target when
`apply` writes, `T4` is the largest timestamp in 4.x machine records, and `sourceSkew` (`10s` default) is the clock skew
4.x allowed. After migration, the first time-based ID waits until the clock passes `W` (at most about `sourceSkew`).

## Get the tool

`cosid-migration.jar` is an executable fat jar (Java 21) attached to each release, or built locally with
`./gradlew :migration:shadowJar` (`migration/build/libs/cosid-migration.jar`).

```bash
java -jar cosid-migration.jar --help
```

Source and target may use different store types (Redis → JDBC, MongoDB → ZooKeeper, …):

| Location | 4.x data read | 5.0 data written |
|---|---|---|
| `jdbc:<url>`, options `user`/`username`, `password` | `cosid(name, last_max_id)`, `cosid_machine` (`segmentTable`, `machineTable`) | `cosid_range`, `cosid_slot`, `cosid_namespace` (`rangeTable`, `slotTable`, `namespaceTable`, `initSchema=true`, `dialect`) |
| `redis://` / `rediss://`, options `user`/`username`, `password`, `cluster=true` | `cosid:{ns.name}.adder`, `cosid:{ns}:*` machine keys | `cosid:{key}`, `cosid:{key}:sealed`, `cosid:{ns}:meta`, `:slot`, `:free`, `:live` |
| `mongodb://` / `mongodb+srv://`, options `user`/`username`, `password`, `database` (`cosid_db`), `authSource` | `cosid`, `cosid_machine` | `cosid_range`, `cosid_namespace`, `cosid_slot` |
| `zookeeper://host:port[,host:port][/chroot]` | `/cosid/{ns}.{name}`, `/cosid/{ns}/…` | `/cosid/range/{key}`, `/cosid/slot/{ns}/…` |

Provide passwords on every command via `--from-option password=…` / `--to-option password=…` (and
`--machine-from-option` / `--machine-to-option`) or environment variables `COSID_MIGRATION_FROM_PASSWORD`,
`COSID_MIGRATION_TO_PASSWORD`, `COSID_MIGRATION_MACHINE_FROM_PASSWORD`, `COSID_MIGRATION_MACHINE_TO_PASSWORD`.
Passwords are never written to `plan.json`.

## The runbook

### 1. Stop every 4.x instance

Stop **every** 4.x instance of the namespace—including segment-only services and Manual or StatefulSet instances, which
leave no machine records behind. Because no store can prove every client stopped, the tool enforces three safeguards:
explicit confirmation (`--confirm-stopped`), a quiet-period watch (`--observe`), and source sealing (step 3).

### 2. Plan (read-only)

```bash
java -jar cosid-migration.jar plan \
  --from redis://redis-4x:6379 \
  --to jdbc:mysql://db/cosid --to-option user=cosid \
  --namespace shop \
  --layout-config application.yaml     # 4.x configuration: layouts, group patterns, share
```

Read the full report: mapped keys and target values, `NOT MIGRATED` keys and reasons, the `W` estimate, layout checks,
and warnings. Resolve every issue and re-run `plan`:

- **`--profile <name>`** (repeatable; `--profile default` when production names no profile): required whenever the file
  contains conditional documents (`spring.config.activate.on-profile` or legacy `spring.profiles` after `---` in YAML or
  `#---` / `!---` in `.properties`) that set `cosid.*` keys. Matching documents merge in file order like Spring Boot,
  and the report lists merged and excluded documents. Without `--profile`, such files are refused so another profile's
  machine ID, epoch, or namespace cannot leak in. Pass the same `--profile` values to `apply` and `config`.
  - **Never combine profiles from separate deployments** (e.g. `eu` and `us`): the last document wins for all of them.
    Run `config` once per deployment with its own `--profile` and `--output`. One `plan` and `apply` serve them all
    while namespace, stores, and group patterns match (layouts may differ; `config` warns).
  - **Placeholders and `on-cloud-platform`:** files with `${..}` or Maven `@..@` placeholders in `on-profile` or
    `spring.profiles.*`, or `spring.config.activate.on-cloud-platform` conditions affecting `cosid.*` keys, are refused.
    Pass explicit `--profile` values or a resolved copy of the file (for `@..@`, the file from the built jar).
  - **YAML aliases, merge keys, and relaxed duplicate map keys:** YAML aliases (`*name`) and merge keys (`<<`) are
    refused because the parser does not expand them as Spring Boot does—pass an expanded copy without anchors, aliases,
    or merge keys. Across merged documents, different relaxed spellings of the same map entry (for example `trade-id` in
    one document and `tradeId` in another under `cosid.segment.provider`, `cosid.snowflake.provider`, `cosid.generators`,
    or `cosid.stores`) are refused—unify the spelling across every document.
  - Only the given file is read; sibling `application-<profile>.yaml` files and `spring.config.import` are not loaded.
- **`--rename old=new`:** rename a 4.x segment whose name is invalid in 5.0 (contains `/`) or needs a new name. The 4.x
  share `__share__` maps to `default` (or `segment-share` when the 4.x snowflake share is also enabled).
- **`--group-pattern name=yyyy-MM-dd`:** declare the 4.x group pattern for a grouped segment whose keys are not 5.0
  presets (`yyyy`, `yyyyMM`, `yyyyMMdd`) of years `2013`–`2099` when `--layout-config` does not supply it (`2612` is
  `yyMM` December 2026 and is listed as `NOT MIGRATED` without a pattern). Keys are reformatted to the preset of the
  same granularity. **Every period is migrated, including past ones**, because 4.x used the server's default zone.
- **`--group-locale fr-FR`:** the 4.x JVM's default format locale when a group pattern contains text such as `MMM`
  (`2026-nov.` in French); defaults to `Locale.ROOT` and is saved in `plan.json` for `apply`.
- **`--slot-bits`** (defaults to 4.x `machine-bit`, 10) and **`--tolerance`** (`1s`): slot parameters of the 5.0
  namespace.
- **`--machine-from <4.x store>` and `--machine-to <5.0 store>`:** required when 4.x stores machine IDs separately from
  segments (`cosid.machine.distributor.type` ≠ `cosid.segment.distributor.type`); `plan` checks this against
  `--layout-config` and refuses an undeclared split.
- **`--target-config application-5.yaml`:** validate layouts against a hand-written 5.0 config instead of the converted
  4.x layouts.
- **Store options:** validated like 5.0 stores (case, `-`, and `_` ignored: `range-table` equals `rangeTable`); unknown
  or misspelled keys are refused so data cannot silently land in default tables.

Full option reference and JSON schemas:
[migration/README.md](https://github.com/Ahoo-Wang/CosId/blob/main/migration/README.md#commands).

Key mapping: `{ns}.{name}` → `{ns}/{name}`; grouped `{ns}.{name}@{groupKey}` → `{ns}/{name}/{period}`.

### 3. Apply

```bash
java -jar cosid-migration.jar apply --plan plan.json --confirm-stopped --layout-config application.yaml
```

1. **Quiet period (`--observe`, `2m` default):** snapshots every 4.x segment and machine record, waits `--observe`,
   re-reads, and **aborts on any change** (a 4.x instance is still running).
2. **Seal sources** (on by default; `--no-seal-source` disables): atomically adds `--seal-gap` (`2^40` =
   `1099511627776`; keep constant across runs) to each 4.x segment and derives `lastMaxId = sealed − sealGap`. Each
   completed seal is recorded atomically in a sibling `<result>.seals.json` checkpoint tied to `planSha256` and
   `namespace` so reruns skip only already-sealed keys. A missed 4.x instance receives ranges far above 5.0's, and
   `verify` reports it.
3. **Write target:** raises each 5.0 range key to `next = lastMaxId + 1 + gap`, writes namespace metadata
   `{limit, tolerance, slotOffset}`, and prepares every slot with `next_floor = W`. Target values only ever rise
   (`max(current, planned)`).

**Redis replicated writes:** when the written primary has connected replicas, every write (seal, raise, slot
preparation) runs on that key's primary connection followed by `WAIT 1` (5 s timeout). If no replica acknowledges within
5 s or the connection drops during the write or `WAIT`, `apply` aborts because a failover could lose the write. Fix
Redis replication and rerun `apply`; any segment whose seal failed is sealed again, which may shift its first 5.0 ID up
by one more seal gap if the earlier write succeeded.

Additional `apply` options:

- `--allow-unmigrated <ns>.<name>`: allow specific `NOT MIGRATED` keys to be skipped (otherwise `apply` aborts). Ensure
  no 5.0 generator issues into their ID space.
- `--gap <n>` (`0`): extra margin added above `lastMaxId + 1` on every migrated segment key.
- `--confirm-exclusive <4.x namespace>`: required when 4.x segments use a `namespace` other than `cosid.namespace`
  (see [A segment counter several services share](#a-segment-counter-several-services-share) first).
- `--layout-config`, `--target-config`, `--profile`, `--from-option`, `--to-option`, `--machine-from-option`,
  `--machine-to-option`: re-supply configs, profiles, and store passwords.

`apply` is idempotent and can be rerun safely after crashes or timeouts. It refuses if the 5.0 namespace already has
live slot leases or mismatched slot parameters. Its output `apply-result.json` records `T_apply`, `W`, and `notBefore`
(ISO-8601).

### 4. Verify

```bash
java -jar cosid-migration.jar verify --plan plan.json --result apply-result.json
```

Re-reads both stores and verifies M1–M3, verifies no 4.x segment or machine record advanced after the seal, and checks
that no unmigrated 4.x key exists outside `--allow-unmigrated`. Exit code `1` indicates a problem. `verify` remains
valid even after 5.0 starts. A `WARNING` on own-namespace segments means the result came from a pre-5.1.2 tool without
`confirmedExclusive`—[audit other services](#a-segment-counter-several-services-share).

### 5. Convert the configuration

```bash
java -jar cosid-migration.jar config --input application.yaml --result apply-result.json \
  --output application-5.yaml --zone Asia/Shanghai
```

Converts 4.x `cosid.*` settings into the 5.0 model. **Review every comment written at the top of the output file before
starting 5.0.** `config` fails unless every segment generator continues a key in `apply-result.json` (periodic
generators require a key matching their 4-, 6-, or 8-digit period length); name generators 4.x never issued from with
`--allow-new <generator>`. Pass `--profile` when the file has profile documents. Static slots receive `not-before: W`.
4.x proxy configs convert to a `remote` store (`baseUrl`, `token`, `connectTimeout`, `requestTimeout`).

**`--zone` is the time zone the 4.x servers ran in.** It applies wherever the 4.x config specifies no zone (grouped
segments and friendly text without `zone-id`). Without `--zone`, `config` uses the local machine's zone and prints it
in the report. For a friendly `CosIdGenerator`, a zone behind the 4.x servers (e.g. UTC for `Asia/Shanghai` servers)
causes 5.0 to repeat local timestamps 4.x already wrote—and the text is the entire ID.

Key conversion rules:

- **Stores follow `apply`:** `cosid.stores` uses `target` and `machineTarget` from `apply-result.json` (carrying over
  JDBC table options, Mongo `database`, Redis `cluster`, and ZooKeeper `connectString`, never passwords). After
  cross-type migration (e.g. Redis → JDBC), add the new store artifact and client (`DataSource` for JDBC). Each migrated
  plain segment also receives `initial-offset` set to its migrated `next` value as defense-in-depth.
- **4.x store options & timeouts:** `redis.wait-replicas: N` → `wait: N`, `jdbc.fetch-plan` → `fetchPlan`,
  `mongo.write-concern` → `writeConcern`, `cosid.zookeeper.retry.*` → `retry.{baseSleepTime,maxRetries,maxSleep}`. If a
  store `timeout` exceeds the default `3s` `reserve-timeout`, `config` raises affected generators' `reserve-timeout` to
  match. Dotted entry names are bracketed (`"[orders.Order]"`) in output YAML.
- **Friendly text padding:** 4.x `snowflake_friendly` and `@AsString(FRIENDLY_ID)` did not zero-pad node/sequence
  (`…-1-5`), while 5.0 defaults to padding (`…-0001-0005`). `config` writes `pad-start: false` to preserve 4.x text; in
  code pass `@AsString(padStart = false)`. Both forms decode.
- **Friendly text in DST / rollback zones:** friendly text carries no offset, so two IDs can share one text during the
  repeated DST hour. Because a `cosid80` ID is text-only, 5.0 refuses rollback zones: `config` writes the zone's largest
  upcoming fixed offset (`Europe/Berlin` → `"+02:00"`, `America/New_York` → `"-04:00"`) and reports it so new texts never
  step backward into 4.x texts. In winter, texts show time ahead of wall clock and old winter 4.x texts decode earlier.
  Snowflakes keep their zone (numeric IDs stay unique) with a report warning.
- **Group patterns & periods:** `plan` reformats 4.x group keys to 5.0 presets (`yyMMdd` → `yyyyMMdd`), while `config`
  writes `group.pattern` into the `period` codec item's `pattern` so grouped string IDs keep the 4.x format
  (`TO-261124-1`). **The 5.0 period follows `group.pattern`, not `group.by`**: `by: year_month_day` + `yyMM` counts per
  month (`period: YEAR_MONTH`). Patterns with no 5.0 period (no year, weekly/quarterly, no date field), locale-ambiguous
  patterns (`YYYY-'W'ww-e`, `yyyyMMMMM`), or patterns finer than `group.by` are refused by `config` (warned by `plan`);
  `YYYYMMdd` can be rewritten to `yyyyMMdd` in a copy passed to `plan`, `apply`, and `config` (avoid New Year week).
- **Refused non-equivalent layouts & codecs:** `cosid.generator` layouts with `timestamp-bit + sequence-bit > 63` or
  total bits `≤ 63`, and `to-string` with `pad-start: true` and `char-size < 19`, are refused.
- **Own-namespace snowflakes and segments:** snowflakes get a named machine
  ([below](#a-shared-cosidgenerator-namespace)); segments require `confirmedExclusive` or `--confirm-exclusive`
  ([below](#a-segment-counter-several-services-share)).

::: warning Migrated with `cosid-migration` 5.0.0 to 5.1.1?
Those versions silently misread some configurations. Re-check with 5.1.2 or later by running `verify` on the old plan
and result, running `config` on the old 4.x file into a new `--output`, and diffing against your running 5.0 config:

- Multi-document files with `on-profile` merged all documents (potentially applying another profile's slot, epoch, or
  namespace).
- A `group.pattern` coarser than `group.by` (e.g. `yyyyMM` with `year_month_day`) became `YEAR_MONTH_DAY`, restarting at
  1 each day.
- `yyMM` or `yyMMdd` keys without `--layout-config` / `--group-pattern` migrated `2612` as year 2612, so 5.0 started
  December 2026 at 1 (`verify` now detects this).

If the configs differ, do **not** deploy the new output blindly:

- **Epoch:** switch immediately if the new epoch is earlier than the running 5.0 epoch. If 5.0 already runs an earlier
  epoch, keep it (switching to a later epoch would revisit 5.0's own IDs).
- **Machine slot:** stop all instances first, then deploy the new output.
- **Namespace:** stop all instances, wait for the last 5.0 ceiling (`ttl + tolerance`, 31 s default) to pass, advance
  segments in the correct namespace past all IDs 5.0 issued, then start with the new output.
- **Misread keys:** stop 5.0, re-run `plan` and `apply` with the new tool, and deploy the new output.
- **Period:** stop 5.0, read the max `next_value` across the current month's day keys (e.g. JDBC
  `select max(next_value) from cosid_range where range_key like 'shop/order/202612__';`; see
  [backends](../backends/index.md)), re-run `plan` + `apply` (with `--gap <max>` if unsealed), set `initial-offset` ≥
  that value for the current month, and remove `initial-offset` once the month ends.
:::

4.x `CosIdGenerator` property mapping:

| 4.x `cosid.generator.*` | 5.0 `cosid.generators.<name>.*` (strategy `cosid80`) |
|---|---|
| `type: radix62` / `radix36` / `friendly` | `codec[0]`: `radix: { radix: 62 }` / `radix: { radix: 36 }` / `friendly` |
| `timestamp-bit` (44), `machine-bit` (20), `sequence-bit` (16) | `time-bits`, `node-bits`, `seq-bits` (same defaults) |
| `sequence-reset-threshold` (32767) | `seq-reset-threshold` (values past sequence max are clamped to max) |
| `zone-id` | `codec[0].friendly.zone` (converted to fixed offset if zone rolls clocks back) |
| `pad-start` (`true`, friendly only) | `codec[0].friendly.pad-start` (`true`) |
| `namespace` | `machine: generator` + `cosid.machines.generator.namespace` ([below](#a-shared-cosidgenerator-namespace)) |

Other keys: `cosid.metrics.generated.enabled` keeps its 4.x name. To disable all meters (4.x `cosid.metrics.enabled`),
set `management.metrics.enable.cosid: false`. Health contributor is `cosid` (`/actuator/health/cosid`,
`management.health.cosid.enabled`). Any unknown `cosid.*` key fails startup.

### 6. Start 5.0

Deploy with the converted configuration and 5.0 artifacts (below). The first time-based ID waits until the clock passes
`W` (at most about `sourceSkew`).

### Later: purge old periods

At runtime, periodic keys are sealed and never deleted (D23). Physical deletion is strictly offline (**every 5.0
instance stopped**):

```bash
java -jar cosid-migration.jar purge --to jdbc:… --namespace shop --before 20250101 --dry-run
java -jar cosid-migration.jar purge --to jdbc:… --namespace shop --before 20250101 --confirm-stopped
```

`purge` deletes only sealed keys matching the period length of `--before` (`yyyy`, `yyyyMM`, or `yyyyMMdd`) strictly
before `--before`; unsealed keys are kept and reported. Exit codes for every command: `0` success, `1` check failed or
aborted, `2` usage error.

## Stop-the-world migration without the tool

**`cosid-migration` remains the recommended path**: it enforces the quiet period, seals 4.x counters, writes floor `W`,
and verifies M1–M3. Simple deployments may instead migrate manually during downtime, taking full responsibility for
M1–M3.

### When a manual migration is possible

Only when **every** generator in the namespace is one of:

- **A time-based generator with an unchanged layout:** Snowflake or CosIdGenerator using 4.x default epoch, time unit,
  and bit widths (which 5.0 presets preserve).
- **A plain (non-periodic) segment**, including `__share__` (5.0 `default`). An own-namespace 4.x segment only when
  [no other service shares it](#a-segment-counter-several-services-share).

**Use the tool** for:

- Periodic (grouped) segments (`initial-offset` applies to every newly created period key, breaking daily/monthly reset
  from 1).
- Custom layouts or custom epochs (including second-based Snowflake with a custom epoch).
- Large key counts or when you want quiet-period detection, automatic sealing, and `verify`.

As with the tool, stop every 4.x instance before starting 5.0.

### Time-based generators

1. **Stop every 4.x instance** and record the stop timestamp. A forgotten 4.x instance sharing a machine ID with 5.0
   will issue duplicate IDs.
2. **Stay down** for at least the maximum host clock skew (include 4.x's 10 s host-ahead allowance) and **at least
   1 minute**.
3. **Verify NTP sync on every host** (`chronyc tracking`, `timedatectl`) so skew stays within the downtime.
4. With `StaticSlot`, also set `not-before` so lagging hosts wait before issuing:

   ```yaml
   cosid:
     machine:
       static:
         not-before: 2026-11-01T02:00:10Z   # stop time + max clock skew
   ```

5. **Friendly `CosIdGenerator` (`type: friendly`):** set 5.0's `zone` to 4.x's `zone-id` (or server system zone), or to
   its largest upcoming fixed offset (e.g. `"+02:00"` for `Europe/Berlin`) if that zone rolls clocks back. Never use a
   zone or offset behind 4.x.
6. **Start 5.0.**

::: warning Lagging hosts are not fenced automatically
Without the tool, leased 5.0 slots start with `next_floor = 0`: a host lagging behind by more than the downtime will not
be blocked and can overlap 4.x timestamps. Only downtime duration and NTP verification protect leased slots.
:::

### Plain segments

1. **Stop every 4.x instance.**
2. **Read each segment's 4.x `last_max_id`** (`__share__` for the share):

   | 4.x backend | Location | Read |
   |---|---|---|
   | JDBC | table `cosid`, `name = '{ns}.{name}'` | `select last_max_id from cosid where name = 'shop.order';` |
   | Redis | string `cosid:{ns.name}.adder` | `GET "cosid:{shop.order}.adder"` |
   | MongoDB | collection `cosid`, `_id = '{ns}.{name}'` | `db.cosid.findOne({_id: "shop.order"}).lastMaxId` |
   | ZooKeeper | node `/cosid/{ns}.{name}` (8-byte big-endian) | Read with `cosid-migration plan` (`zkCli` cannot decode binary longs) |

3. **(Recommended) Seal by hand:** atomically add `2^40` (`1099511627776`) and compute
   `last_max_id = sealed − 1099511627776`:

   | 4.x backend | Manual seal |
   |---|---|
   | JDBC | In one transaction: `update cosid set last_max_id = last_max_id + 1099511627776 where name = 'shop.order';` then `select last_max_id from cosid where name = 'shop.order';` |
   | Redis | `INCRBY "cosid:{shop.order}.adder" 1099511627776` |
   | MongoDB | `db.cosid.findOneAndUpdate({_id: "shop.order"}, {$inc: {lastMaxId: NumberLong("1099511627776")}}, {returnDocument: "after"})` |
   | ZooKeeper | No shell command; use `cosid-migration` if you want sealing |

4. **Set `initial-offset = last_max_id + 1` on each 5.0 generator** (see
   [generator configuration](../../reference/config/generators.md); share maps to `default`):

   ```yaml
   cosid:
     namespace: shop
     generators:
       order:
         strategy: segment
         store: main
         initial-offset: 120001   # 4.x last_max_id was 120000
   ```

5. **Start 5.0.**

::: warning `initial-offset` applies to new keys only
`initial-offset` takes effect only when 5.0 creates the range key for the first time. Configure it **before 5.0 first
starts** and verify the key does not already exist in the 5.0 store.
:::

## Rollback

Stop every 5.0 instance of the namespace first: 4.x and 5.0 never run side by side on rollback either.

- **Sealed segments — existing keys only** (`apply` without `--no-seal-source`, or manual seal): `apply` seals only the
  4.x keys that existed in the 4.x store when it ran (listed in `apply-result.json`). Those keys are safe to reuse as-is
  in 4.x while 5.0 reserved fewer than `2^40` IDs on each. **Sealing does not protect keys created by 5.0 after
  `apply`** (next item).
- **New segment keys opened by 5.0 after `apply` (sealed or not):** **do not start 4.x as-is** if 5.0 opened any new
  range key after migration—such as a new day, month, or year period of a periodic segment, or a plain segment absent
  from 4.x at `apply` time (`--allow-new` or added later). Because those keys do not exist in 4.x, starting 4.x
  auto-initializes them at its configured offset (`0` by default) and reissues IDs 5.0 already issued (with `config`
  keeping the 4.x grouped text format, string IDs collide directly).

  Before starting 4.x, inspect the 5.0 store for every range key of the namespace not sealed in 4.x (`cosid_range` in
  JDBC/MongoDB, `cosid:{<ns>/*}` in Redis, `/cosid/range/<ns>/…` in ZooKeeper; see [backends](../backends/index.md)),
  read its 5.0 `next`, and initialize the matching 4.x counter to **at least `next`** (or `next + 1099511627776`):

  | 4.x backend | Initialize missing 4.x counter (`<next>` ≥ 5.0 `next`, or `next + sealGap`) |
  |---|---|
  | JDBC | `insert into cosid (name, last_max_id, last_fetch_time) values ('shop.order@20261225', <next>, 0);` |
  | Redis | `SET "cosid:{shop.order@20261225}.adder" <next>` |
  | MongoDB | `db.cosid.insertOne({_id: "shop.order@20261225", lastMaxId: NumberLong("<next>"), lastFetchTime: NumberLong("0")})` |
  | ZooKeeper | Create `/cosid/shop.order@20261225` with the 8-byte big-endian value using a ZooKeeper client (Curator `create().creatingParentsIfNeeded().forPath(...)`) while every 4.x and 5.0 instance is stopped |

  Use the 4.x key name: `{ns}.{name}` for plain segments (`{ns}.__share__` for share, original pre-`--rename` name, and
  original own namespace if any) or `{ns}.{name}@{groupKey}` for periodic segments formatted in the **4.x
  `group.pattern`** (e.g. `20261225` for `yyyyMMdd`, `261225` for `yyMMdd`).
- **Unsealed segments** (`apply --no-seal-source`, or manual migration without sealing): **do not start 4.x as-is.** 4.x
  would resume from `last_max_id` and reissue IDs 5.0 issued from `last_max_id + 1`. Advance every migrated 4.x counter
  above everything 5.0 reserved (e.g. add `2^40` when 5.0 reserved fewer than `2^40` IDs, otherwise set ≥ 5.0 `next`), and
  initialize any new 5.0 keys as above:

  | 4.x backend | Advance migrated 4.x counter |
  |---|---|
  | JDBC | `update cosid set last_max_id = last_max_id + 1099511627776 where name = 'shop.order';` |
  | Redis | `INCRBY "cosid:{shop.order}.adder" 1099511627776` |
  | MongoDB | `db.cosid.updateOne({_id: "shop.order"}, {$inc: {lastMaxId: NumberLong("1099511627776")}})` |
  | ZooKeeper | Write the 8-byte big-endian value of `/cosid/shop.order` via a ZooKeeper client (Curator `setData`) while every 4.x and 5.0 instance is stopped |

- **Time-based IDs:** wait until the last 5.0 ceiling has passed (lease `ttl + tolerance`, `31s` default) before
  starting 4.x.
- **Friendly `CosIdGenerator` zone:** if 5.0 ran with a different zone than 4.x wrote in (fixed offset or `--zone`), set
  `cosid.generator.zone-id` on every 4.x server to that same zone (`"+02:00"` in YAML, unquoted in `.properties`), or
  wait the offset difference in addition to the ceiling.

## A shared CosIdGenerator namespace

- **Shared `cosid.generator.namespace` migrates once before any service.** When 4.x sets `cosid.generator.namespace`
  differently from `cosid.namespace`, 5.0 maps it to the named machine `cosid.machines.generator`:
  1. Migrate the shared namespace once: `plan --namespace <shared> --layout-config <service.yaml>`, then `apply`. By
     default 5.0 slots sit at the top of the node space (`2^node-bits − 2^bits`; override with `--slot-offset`) and
     `plan` reports `headroom` (`guaranteed: false` when keeping 4.x bit widths). With `slot-offset > 0`, 4.x keeps
     running while services migrate one by one (keep 4.x instances below `slot-offset`; `verify` checks this). Pass
     `--slot-offset 0` to migrate at once with all sharing services stopped.
  2. Migrate each service as usual: `apply` refuses until step 1 finishes, and `config` writes
     `cosid.machines.generator` + `machine: generator`. All sharing services must use identical `bits`, `tolerance`,
     `slot-offset`, and (for friendly text) `zone`.
- **Own-namespace snowflake migrates the same way.** A 4.x snowflake with its own `namespace` becomes
  `cosid.machines.<sanitized-namespace>` with `machine: <name>`. Migrate that namespace once before each service. Its
  slot bits default to its `machine-bit` (default offset `0`, stop-the-world; lower `--slot-bits` to allow a rolling
  `--slot-offset`).

## A segment counter several services share

In 4.x, services writing the same table share a counter via `cosid.segment.provider.<name>.namespace` (or
`cosid.segment.share.namespace`). Because 5.0 segments have no namespace of their own (`{cosid.namespace}/{name}`),
migrating per service splits `shared.order` into `svc-a/order` and `svc-b/order`, issuing duplicate IDs. `plan` warns,
and `apply` / `config` refuse until you choose:

- **No other service uses it:** pass `--confirm-exclusive <4.x namespace>` to `apply` (and to `config` if using a
  pre-5.1.2 result). The only exception is services with the same `cosid.namespace` converted via `config` from the same
  `apply-result.json`. Always supply `--layout-config` containing those definitions to `plan` and `apply`.
- **Other services share it:** migrate the shared namespace once on its own:
  1. Stop every 4.x service using that counter.
  2. Write `shared.yaml` with `cosid.namespace: shared`, the services' `cosid.segment.distributor`, and every segment
     stored in `shared` (`cosid.segment.share.enabled: false` unless `__share__` is included).
  3. Run `plan --namespace shared --layout-config shared.yaml`, `apply`, `verify`, and `config --input shared.yaml`:
     `shared.order` → `shared/order` without splitting or needing `--confirm-exclusive`.
  4. Remove those definitions from each service's 4.x config (explicitly set `cosid.segment.share.enabled: false` if
     removing the share) and migrate the remaining config normally.
  5. In 5.0, issue from the `cosid.namespace: shared` generators (directly in apps with `cosid.namespace: shared`, via a
     second non-Spring-managed `CosIdRuntime` in code, or centrally via
     [cosid-server](../server.md#issuing-ids-from-the-server)).

If `verify` warns after 5.0 is already running, check every other service's 4.x config for the same segment names in
that namespace (5.0.0–5.1.1 tools split such counters silently).

## Ids in static code

5.0 has no global singleton (`DefaultIdGeneratorProvider.INSTANCE` is gone, D17):

1. **Inject the generator bean:** `default` is the primary `IdGenerator` bean; every named generator is a bean of its
   own name (`@Qualifier("order") IdGenerator`).
2. **If static access is unavoidable** (entity constructors, static utilities), maintain an application-owned holder
   bound when the context starts and cleared on close:

```java
@Component
public class Ids implements SmartInitializingSingleton, DisposableBean {
    private static volatile IdGenerator generator;
    private final IdGenerator injected;

    public Ids(IdGenerator generator) {          // the `default` generator, the primary IdGenerator bean
        this.injected = generator;
    }

    @Override
    public void afterSingletonsInstantiated() {
        generator = injected;
    }

    @Override
    public void destroy() {
        generator = null;
    }

    public static long next() {
        IdGenerator current = generator;
        if (current == null) {
            throw new IllegalStateException("CosId is not started yet, or its context is closed");
        }
        return current.generate();
    }
}
```

   Calls before startup or after close fail cleanly instead of reading a closed runtime. Keep one holder per context (or
   avoid static holders) if multiple Spring contexts share a JVM.
3. **Without Spring:** the code calling `CosIdRuntime.start` owns the runtime (and closes it) and passes generators to
   callers.

## Artifacts and code

| 4.x | 5.0 |
|---|---|
| `cosid-spring-boot-starter` with Gradle feature variants | `cosid-spring-boot-starter` + `cosid-store-<backend>` |
| `cosid-spring-redis`, `cosid-jdbc`, `cosid-mongo`, `cosid-zookeeper` | `cosid-store-redis`, `-jdbc`, `-mongo`, `-zookeeper` |
| Proxy client / proxy server | `cosid-store-remote` / `cosid-server` image (new API only) |
| `cosid-jackson`, `cosid-mybatis`, `cosid-spring-data-jdbc`, `cosid-activiti`, `cosid-flowable`, `cosid-axon` | Same artifacts (D29), each depending on `cosid-core` and its library only |
| `@AsString` of `cosid-jackson` | Renamed attributes (`value` → `codec`, `radixCharSize` → `width`, …; see [Jackson](../integrations/jackson.md#from-4-x)); Jackson 3 only |
| `cosid-accessor` | `cosid-core` (`me.ahoo.cosid.accessor`) |
| `cosid-test` | `cosid-store-tck` |
| `cosid-dependencies` | `cosid-bom` |
| `cosid-sharding` | `cosid-sharding` (`ShardingRange` replaces Guava `Range`) |
| Java 17 | **Java 21**, Spring Boot 4.2.1+ (5.0.0–5.1.1: 4.1.2+) |

| 4.x API | 5.0 |
|---|---|
| `SnowflakeId`, `MillisecondSnowflakeId`, `SecondSnowflakeId`, `ClockSync*`, `StringSnowflakeId` | `IdGenerator` beans; `TimeBasedGenerator`, `Layout`, `ClockRegressionPolicy`; text via codecs |
| `SegmentId`, `SegmentChainId`, `DefaultSegmentId` | `SegmentGenerator` with `BatchPolicy` |
| Grouped segments, `generateGrouped` | `PeriodicSegmentGenerator`, `GroupedId` |
| `CosIdGenerator` (Radix62 / Friendly) | `cosid80` + `PartsCodec` |
| `IdConverter`s | `IdCodec`: `Radix`, `Friendly`, `DatePrefix`, prefix / suffix |
| `SnowflakeIdStateParser` | `Layout.unpack`, `Friendly.decode` |
| `IdGeneratorProvider`, `DefaultIdGeneratorProvider.INSTANCE`, share | `CosIdRuntime`, generator `default` ([in static code](#ids-in-static-code)) |
| `IdGeneratorProvider.set(name, generator)` | `strategy: custom` + `ref: <bean>` (`GeneratorSpec.Custom`), or `GeneratorSpec.Instance` in `RuntimeSpecCustomizer` |
| `MachineIdDistributor`s, guarder, `~/.cosid-machine-state` | `cosid.machine.leased` / `static` ([slot lease](../concepts/slot-lease.md)) |
| `IntegerIdGenerator`, `UncertaintyIdGenerator`, `LazyIdGenerator` | `IdGenerators.toInt`, `.uncertain`, `.lazy` |
| `IdGenerator.generateAsString()`, `idConverter()` | `runtime.stringGenerator(name)`, `runtime.text(name)`, `runtime.get(name, IdCodec.class)`. **Default text changed:** 4.x used radix 62 padded to 11 chars; 5.0 without a codec is decimal (`config` writes radix 62 for Spring; in code use `CodecSpec.Radix(62, 11, true)`) |
| `me.ahoo.cosid.annotation.@CosId` | `me.ahoo.cosid.accessor.@CosId` |
| `CosIdEventListener` | `GeneratorListener` (`RuntimeOptions.listener`) |
| `Stat`, `Statistical` | `CosIdRuntime.describe()` (`GeneratorInfo`) |
| `UuidGenerator` (random UUIDv4) | `IdGenerators.uuid()`; time-ordered UUIDs via `strategy: uuidv7` ([generators](../../reference/config/generators.md#uuidv7)) |
| `CosIdStoreProvider` | `StoreProvider` |
| `Customize*Properties` | `RuntimeSpecCustomizer` |
| Actuator DELETE of a generator | `cosid.generators.<name>.disabled: true` |
| `guarder.fail-fast: false` | Removed: trades uniqueness for availability (P1) |
