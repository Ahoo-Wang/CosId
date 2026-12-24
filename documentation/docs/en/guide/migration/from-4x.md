# Migrating from 4.x to 5.0

5.0 keeps no compatibility code (D1): not the API, not the configuration, not the store formats. The one bridge is
the offline tool **`cosid-migration`**. It reads the 4.x data, writes the 5.0 data so that new ids can never collide
with ids 4.x issued, and converts the configuration.

::: danger No mixed fleets
4.x and 5.0 **never run in the same namespace**, not even for a moment. Every 4.x instance of the namespace stops
before the migration, and 5.0 starts after it. This is not a rolling upgrade.
:::

A simple deployment may also migrate by hand during a downtime, without the tool: see
[Stop-the-world migration without the tool](#stop-the-world-migration-without-the-tool).

## What the tool guarantees

| # | Constraint | How |
|---|---|---|
| M1 | segments: 5.0's first range lies past everything 4.x reserved | per key, `next = lastMaxId + 1 + gap` |
| M2 | time-based ids: 5.0's first timestamp lies after every 4.x timestamp | every slot of the namespace gets `next_floor = W` |
| M3 | 5.0 and 4.x time-based ids never meet in one column | the 4.x layout and epoch are kept (D16); `plan` checks custom ones |

`W = max(T_apply, T4 + 1s) + sourceSkew`: `T_apply` is the target store's clock when `apply` writes, `T4` the largest
timestamp in the 4.x machine records, `sourceSkew` (10s) the clock skew 4.x allowed. After the migration the first
time-based id waits until the clock passes W, at most about `sourceSkew`.

## Get the tool

`cosid-migration.jar` is an executable fat jar (Java 21), attached to the release, or built with
`./gradlew :migration:shadowJar` (`migration/build/libs/cosid-migration.jar`).

```bash
java -jar cosid-migration.jar --help
```

Source and target may be different store types (Redis → JDBC, MongoDB → ZooKeeper, …):

| Location | 4.x data read | 5.0 data written |
|---|---|---|
| `jdbc:<url>`, options `user`, `password` | `cosid(name, last_max_id)`, `cosid_machine` | `cosid_range`, `cosid_slot`, `cosid_namespace` (`initSchema=true` creates them) |
| `redis://` / `rediss://`, option `cluster=true` | `cosid:{ns.name}.adder`, the `cosid:{ns}:*` machine keys | `cosid:{key}`, `cosid:{ns}:meta`, `:slot`, `:free` |
| `mongodb://`, option `database` | `cosid`, `cosid_machine` | `cosid_range`, `cosid_namespace`, `cosid_slot` |
| `zookeeper://host:port[/chroot]` | `/cosid/{ns}.{name}`, `/cosid/{ns}/…` | `/cosid/range/{key}`, `/cosid/slot/{ns}/…` |

Passwords go in `--from-option password=…` / `--to-option password=…`, or in `COSID_MIGRATION_FROM_PASSWORD` /
`COSID_MIGRATION_TO_PASSWORD`, on every command. They are never written to `plan.json`.

## The runbook

### 1. Stop every 4.x instance

Stop **every** 4.x instance of the namespace: segment-only services too, and Manual or StatefulSet instances, which
leave no machine record behind. The tool cannot prove they are all stopped, so it protects you in three ways: you
confirm it (`--confirm-stopped`), it watches for changes (the quiet period), and it seals the sources (step 3).

### 2. Plan (read-only)

```bash
java -jar cosid-migration.jar plan \
  --from redis://redis-4x:6379 \
  --to jdbc:mysql://db/cosid --to-option user=cosid \
  --namespace shop \
  --layout-config application.yaml     # the 4.x configuration: layouts, group patterns, the share
```

Read the report. It lists every key with its new key and value, the keys `NOT MIGRATED` and why, the W estimate, the
layout checks and the warnings. Fix what it asks for and plan again:

- `--profile <name>`, repeated for each Spring profile that is active in one 4.x process of production, or
  `--profile default` when it names none: needed when the file has documents with `spring.config.activate.on-profile` that
  set `cosid.*` keys (after `---`, or `#---` in `.properties`). The documents that match are merged as Spring Boot does it,
  and the report lists the ones merged and left out. Without the option such a file is refused: a document of another
  profile would bring its machine id, epoch or namespace. Give the same profiles to `apply` and `config`.
  - **Never name the profiles of different deployments together** (one runs with `eu`, one with `us`): the last document would
    win, and all of them would get its machine id. Run `config` once per deployment, with its own `--profile` and `--output`.
    One `plan` and `apply` serve them all while their namespace, stores and group patterns are the same. Their layouts may
    differ: each keeps its own, and `config` warns about it.
  - If the file activates profiles by a placeholder (`spring.profiles.active: ${STAGE:prod}`, or `@..@`, which Maven fills
    in), name the ones production has instead of `default`, or pass a copy of the file with the value written out; for `@..@`
    that is the file in the built jar.
  - Whether a document with `on-cloud-platform` applies cannot be decided. If it sets `cosid.*` keys, pass a copy of the file
    that keeps the documents that apply in production, without that condition, and leaves out the others.
  - Only the file you name is read, no `application-<profile>.yaml` next to it.
- `--rename old=new`: a 4.x name that is not a valid 5.0 generator name (no `/`), or a name you want changed. The 4.x
  share `__share__` becomes `default`.
- `--group-pattern name=yyyy-MM-dd`: a grouped segment whose group key is not a 5.0 preset (`yyyy`, `yyyyMM`,
  `yyyyMMdd`) of a year from 2013 to 2099, when `--layout-config` does not tell its pattern: `2612` is December 2026 in
  `yyMM`, and without its pattern it is listed as `NOT MIGRATED`. Its keys are reformatted to the preset of the same
  granularity. **Every period is migrated, past ones included**, because 4.x used the server's default zone.
- `--group-locale fr-FR`: the default format locale of the 4.x JVM, when a group pattern has text such as `MMM`
  (`2026-nov.` in French); the root locale by default. Plan records it for apply.
- `--slot-bits` (the 4.x `machine-bit`, 10 by default), `--tolerance` (1s): the slot parameters of the 5.0 namespace.
- `--machine-from <4.x store>` and `--machine-to <5.0 store>`: when 4.x kept the machine ids in another store than the
  segments (`cosid.machine.distributor.type` other than `cosid.segment.distributor.type`), name both; `plan` compares
  them with `--layout-config` and refuses a split it was not told about.
- `--target-config application-5.yaml`: a 5.0 configuration you already wrote; the layout checks use it instead of the
  converted 4.x layouts.
- Account options: `--from-option user=…` / `--to-option user=…`, or `username`, as the 5.0 JDBC store names it;
  `password` (or `COSID_MIGRATION_FROM_PASSWORD` / `_TO_PASSWORD`), which `plan.json` never keeps.
- Store options such as `--to-option rangeTable=ids_range` are checked as the 5.0 stores check theirs: case, `-` and `_`
  do not count (`range-table` is `rangeTable`), and an unknown or misspelt key is refused, so the data cannot end up in a
  default table 5.0 does not read.

All options and what they guard: the [tool's README](https://github.com/Ahoo-Wang/CosId/blob/main/migration/README.md#commands).

Key mapping: `{ns}.{name}` → `{ns}/{name}`; grouped `{ns}.{name}@{groupKey}` → `{ns}/{name}/{period}`.

### 3. Apply

```bash
java -jar cosid-migration.jar apply --plan plan.json --confirm-stopped --layout-config application.yaml
```

1. **Quiet period**: it snapshots every source key and machine record, waits `--observe` (2 minutes), reads them again,
   and **aborts if anything moved**: a 4.x instance is still running.
2. **Seal the sources** (on by default; `--no-seal-source` turns it off): each 4.x segment gets one atomic increment
   of `2^40` (`--seal-gap`; keep it the same across runs), and `lastMaxId` is read from the sealed value. A 4.x instance
   that was missed gets ranges far above 5.0's, and `verify` reports it.
3. **Write the target**: it raises each 5.0 key to `next`, records `{limit, tolerance, slotOffset}`, and prepares every slot with
   `next_floor = W`. The target only ever rises (`max(current, planned)`).

On Redis, each of these writes (the seal, the raise, the slot preparation) waits for a replica when the written node
has one: `WAIT 1`, and `apply` stops with an error if no replica acknowledges within 5 s or the connection is lost
meanwhile, since a failover could lose the write. Check Redis and its replication and run `apply` again. It seals a segment
again whose seal failed this way, which can move its first 5.0 id up by one more seal gap.

Options of `apply` beyond the defaults:

- `--allow-unmigrated <ns>.<name>`: `apply` aborts while the plan has a `NOT MIGRATED` key (a group pattern 5.0
  cannot read, a name with `/`); name each one you accept to leave behind. Its 4.x value is not carried over, so no 5.0
  generator may issue into the same ids.
- `--gap <n>` (0): start every 5.0 key `n` above `lastMaxId + 1`, a margin you choose on top of the seal.
- `--confirm-exclusive <4.x namespace>`: `apply` refuses segments that have a `namespace` other than `cosid.namespace` until
  you say that no other service takes ids from them. Read
  [A segment counter several services share](#a-segment-counter-several-services-share) first.
- `--target-config`, `--layout-config`, `--profile`: as in `plan`, again for the checks. The machine stores of `--machine-from` /
  `--machine-to` come from the plan; `--machine-from-option` / `--machine-to-option` give their options (passwords) again.

`apply` is idempotent. If it stops half way (a crash, a timeout), run it again. It refuses when a 5.0 runtime already
holds a slot in the namespace, or when the namespace has other slot parameters. The result, `apply-result.json`, holds
`T_apply`, W, and `notBefore` (W as ISO-8601).

### 4. Verify

```bash
java -jar cosid-migration.jar verify --plan plan.json --result apply-result.json
```

It reads both stores again and checks M1–M3, and that no 4.x segment or machine record moved after the seal. Exit code
`1` means a problem. The check stays valid after 5.0 has started. A `WARNING` about segments of a namespace of their own
means that the result, from a tool before 5.1.2, does not record that no other service takes ids from them:
[check it](#a-segment-counter-several-services-share).

### 5. Convert the configuration

```bash
java -jar cosid-migration.jar config --input application.yaml --result apply-result.json \
  --output application-5.yaml --zone Asia/Shanghai
```

The 4.x `cosid.*` configuration becomes the 5.0 model. **Everything it could not convert as is sits as comments at the
top of the output: review them.** It fails unless each segment generator has its key in the result, a periodic one a key of
its own period (`yyyy`, `yyyyMM` or `yyyyMMdd`); a generator 4.x never issued from is named with
`--allow-new <generator>`. With documents for some profiles in the file, name the profiles as for `plan` (`--profile`). A static slot gets `not-before: W` from the result. A 4.x proxy configuration becomes
a `remote` store (`baseUrl`, `token`, `connectTimeout`, `requestTimeout`).

**`--zone` is the time zone the 4.x servers ran in.** It counts where the 4.x configuration names no zone: for grouped
segments, and for friendly text without `cosid.snowflake.zone-id` or `cosid.generator.zone-id`. Without the option `config`
takes the zone of the machine it runs on, and the report says which. For a friendly CosIdGenerator a wrong zone repeats ids:
in a zone behind that of the servers, UTC for servers in `Asia/Shanghai`, 5.0 writes local times 4.x has already written,
and the text is the whole id.

- **The stores are those `apply` wrote to**, `target` and `machineTarget` of the result: their type, the JDBC table
  options (`rangeTable`, `slotTable`, `namespaceTable`), the Mongo `database`, Redis `cluster` and the ZooKeeper connect
  string, never a password. After a migration to another type (Redis to JDBC, say) the application needs the module and
  client of that store (a `DataSource` for `jdbc`), not the 4.x one; the report says so, and drops the 4.x options of
  the old type. Each migrated plain segment also gets `initial-offset`, its migrated next value: should 5.0 still open
  a store without the migrated keys, they start past every 4.x id instead of at 1.
- **4.x store options** carry over where 5.0 has them: `redis.wait-replicas: N` becomes `wait: N` (WAIT for N
  replicas), `jdbc.fetch-plan` `fetchPlan`, `mongo.write-concern` `writeConcern`, and the Curator retry of
  `cosid.zookeeper.retry` (`base-sleep-time-ms`, `max-retries`, `max-sleep-ms`) `retry.baseSleepTime`,
  `retry.maxRetries` and `retry.maxSleep`.
- **Friendly text.** The 4.x `snowflake_friendly` converter and `@AsString(FRIENDLY_ID)` did not pad the node and the
  sequence (`…-1-5`); the 5.0 `friendly` codec does by default (`…-0001-0005`). `config` writes `pad-start: false`, so
  the text stays as it was; in code, give `@AsString` `padStart = false`. Both forms decode.
- **Friendly text in a zone that sets its clocks back.** The text has no offset, so two ids can get the same one in the hour
  that comes twice. For the CosIdGenerator the text is the id, and 5.0 does not start with such a zone: `config` writes the
  largest offset the zone has from now on, `+02:00` for `Europe/Berlin` and `-04:00` for `America/New_York`, and reports it.
  No new text is then one 4.x wrote before, which a smaller offset, such as UTC for a zone east of it, does not give. In
  winter the text shows a time ahead of the wall clock, and a 4.x text written in winter decodes to one as much too early.
  A snowflake keeps its zone and its numeric id stays unique; the report says that its text can repeat in that hour.
- **Group patterns.** `plan` reformats the 4.x group keys to the 5.0 preset (`yyMMdd` keys become `yyyyMMdd`), while
  `config` writes the 4.x `group.pattern` as the `period` item's `pattern`, so grouped text ids keep the 4.x form
  (`TO-261124-1`). A pattern that 5.0 cannot read back, such as one with an optional section, cannot: the report says so,
  and those ids carry the preset.
- **The period follows the pattern, not `group.by`.** 4.x counts once per group key: `by: year_month_day` with the pattern
  `yyMM` counts per month, so `config` writes `period: YEAR_MONTH` and says so. A pattern 5.0 has no period for (without the
  year, by week or quarter, without a date field), one whose keys mean another day or month in another locale
  (`YYYY-'W'ww-e`, `yyyyMMMMM`), or one finer than `group.by`, which 4.x cannot write, is refused, and `plan` warns about
  it: take the definition out of the file and write that generator by hand. `YYYYMMdd`, the week's year taken for the
  calendar's, is refused as well, but has a simpler way: write `yyyyMMdd` in a copy of the file and give it to `plan`,
  `apply` and `config`, not in the week of New Year.
- **A snowflake in a namespace of its own** gets a named machine ([below](#a-shared-cosidgenerator-namespace)).
- **A segment in a namespace of its own** converts only when the result records that no other service takes ids from it, or
  with `--confirm-exclusive <4.x namespace>` ([below](#a-segment-counter-several-services-share)).

::: warning Migrated with the tool of 5.0.0 to 5.1.1?
It misread some configurations without a word. Check these cases with the tool of 5.1.2 or later: run `verify` on the old
plan and result, and `config` on the old 4.x file and result with a new `--output`, and compare that output with the
configuration 5.0 runs with.

- The file had documents for some profiles (`on-profile`): all of them were merged, so the machine slot, the epoch or the
  namespace can be those of another profile.
- A `group.pattern` was coarser than `group.by`, such as `yyyyMM` with `year_month_day`: the period became
  `YEAR_MONTH_DAY`, and the count of the month begins at 1 again every day.
- Group keys were `yyMM` or `yyMMdd`, and `plan` had neither `--layout-config` nor `--group-pattern`: `2612` was migrated as
  the year 2612, and 5.0 began December 2026 at 1. `verify` reports such keys now.

Where they differ, 5.0 can have issued ids of 4.x again since the migration. Do not just deploy the new output:

- **Epoch**: take the new one at once if it is earlier than the one 5.0 runs with. If 5.0 runs with the earlier one, keep it:
  its ids are ahead of every 4.x id, and with a later epoch 5.0 would reach its own ids again and repeat them.
- **Machine slot**: take the new output, with every instance stopped first.
- **Namespace**: take the new output, with every instance stopped first and the last 5.0 ceiling passed (the lease `ttl` plus
  `tolerance`, 31s by default): both namespaces hand out the same machine slots. Segments 5.0 counted in the wrong namespace
  do not come along. Before the start, move those of the right one past every id 5.0 issued, as for the period below.
- **Misread keys**: stop 5.0, `plan` and `apply` again with the new tool, and take the new output. Each key goes on past what
  4.x and 5.0 issued from it, 2^40 higher where the 4.x counters are sealed.
- **Period**: 5.0 counted in keys of its days, and `apply` moves only the months 4.x has a key for. A month that began after
  the migration would open at 1 and repeat the numbers of its days. The same goes for a year.
  1. Stop 5.0 and read the largest next value among the day keys of the current month, in JDBC
     `select max(next_value) from cosid_range where range_key like 'shop/order/202612__';`
     ([other stores](../backends/index.md)).
  2. `plan` and `apply` again with the new tool. With `--no-seal-source` add `--gap <that value>`; it moves every counter up.
  3. Take the new output, and set the `initial-offset` of the generator to that value or more: it is where a month without a
     key begins. Remove it when the month is over, or every later month begins there too.
:::

The CosIdGenerator keys map as follows (`config` writes them):

| 4.x `cosid.generator.*` | 5.0 `cosid.generators.<name>.*` (strategy `cosid80`) |
|---|---|
| `type: radix62` / `radix36` / `friendly` | `codec[0]`: `radix: { radix: 62 }` / `radix: { radix: 36 }` / `friendly` |
| `timestamp-bit` (44), `machine-bit` (20), `sequence-bit` (16) | `time-bits`, `node-bits`, `seq-bits` (same defaults) |
| `sequence-reset-threshold` (32767) | `seq-reset-threshold` (same default; a 4.x value beyond the sequence range is taken as its largest) |
| `zone-id` | `codec[0].friendly.zone`; a fixed offset for a zone that sets its clocks back |
| `pad-start` (true, friendly text only) | `codec[0].friendly.pad-start` (true) |
| `namespace` | `machine: generator` + `cosid.machines.generator.namespace` ([below](#a-shared-cosidgenerator-namespace)) |

Other keys: `cosid.metrics.generated.enabled` keeps its 4.x name. The 4.x switch of every meter, `cosid.metrics.enabled`,
has no counterpart: turn the `cosid.*` meters off with Spring Boot's meter filter, `management.metrics.enable.cosid=false`.
The health indicator is `cosid` (`/actuator/health/cosid`, `management.health.cosid.enabled`). A `cosid.*` key 5.0 does not know fails the start.

### 6. Start 5.0

Deploy with the new configuration and the 5.0 artifacts (below). The first time-based id waits until the clock passes
W, at most about `sourceSkew`.

### Later: purge old periods

At run time periodic keys are sealed, never deleted (D23). Removing past periods physically is an offline step, **with every 5.0 instance stopped**: a store must never see the node or row of a key it uses deleted.

```bash
java -jar cosid-migration.jar purge --to jdbc:… --namespace shop --before 20250101 --dry-run
java -jar cosid-migration.jar purge --to jdbc:… --namespace shop --before 20250101 --confirm-stopped
```

Exit codes of every command: `0` done, `1` a check failed or the command aborted, `2` a usage error.

## Stop-the-world migration without the tool

**`cosid-migration` stays the recommended path**: it watches that 4.x really stopped, seals the source data, writes a
floor for time-based generators, and checks the result with `verify`. A simple enough deployment may instead migrate
by hand during a downtime. A manual migration has none of these safeguards: meeting M1–M3 above is entirely up to you.

### When a manual migration is possible

Only when **every** generator of the namespace is one of:

- **a time-based generator with an unchanged layout**: Snowflake or CosIdGenerator whose epoch, time unit and field
  widths are those of 4.x, that is the 4.x defaults (the 5.0 presets keep them).
- **a plain (non-periodic) segment**, share included (the `default` generator in 5.0). A 4.x segment with a `namespace`
  other than `cosid.namespace` only when [no other service shares it](#a-segment-counter-several-services-share).

**Use the tool** for:

- periodic (grouped) segments. A manual migration moves past the 4.x value with `initial-offset`, which is where
  **every new key** starts; a periodic generator creates a new key for every period, so every later period would start
  at that large offset as well: an order number that restarts at 1 every day would no longer start at 1.
- custom layouts or epochs, including a custom epoch on a second-based Snowflake.
- many keys, too many to check one by one; or when you want the safeguards: quiescence watch, automatic seal, `verify`.

As with the tool, 4.x and 5.0 never run in the same namespace: every 4.x instance stops first, 5.0 starts after.

### Time-based generators

1. **Stop every 4.x instance**, and note when the last one stopped (the stop time). A forgotten 4.x instance that holds
   the same machine id as a 5.0 instance issues the same ids at the same moment, and a manual migration will not
   catch it for you.
2. **Stay down** for at least the largest clock skew between any two hosts, and **at least 1 minute**. 4.x also let a
   host run up to 10s ahead of the store: count that in the skew.
3. **Check NTP sync on every host** (`chronyc tracking`, `timedatectl`, …): the skew must be within the downtime.
4. With StaticSlot you can also set a floor: a host whose clock is behind waits until it passes it.

   ```yaml
   cosid:
     machine:
       static:
         not-before: 2026-11-01T02:00:10Z   # stop time + largest clock skew
   ```

5. **Friendly text of the CosIdGenerator** (`type: friendly`): set the `zone` of the 5.0 codec to the zone 4.x wrote in, its
   `cosid.generator.zone-id` or else the system zone of its servers. If that zone sets its clocks back, 5.0 does not start
   with it: set its largest offset, `+02:00` for `Europe/Berlin`. Never set a zone or an offset behind it: 5.0 would write
   local times 4.x has already written, and the text is the whole id.
6. **Start 5.0**.

Why it works: with the same layout the time is in the highest bits, so a later id is always a larger number; the
downtime makes 5.0's first timestamp later than every timestamp 4.x issued.

::: warning A host whose clock is behind is not stopped
The tool writes a floor `W` into every slot of the new namespace. After a manual migration the 5.0 slots have a floor
of 0: a host whose clock is behind by more than the downtime issues ids in the time range 4.x used, and repeats ids if
it holds the same machine id. Leased slots have no floor you can set by hand: only the downtime and the NTP check
protect them.
:::

### Plain segments

1. **Stop every 4.x instance**.
2. **Read each segment's 4.x value, `last_max_id`**. `{ns}` is the 4.x `cosid.namespace`, `{name}` the segment name;
   the share segment is named `__share__`:

   | 4.x backend | Location | Read |
   |---|---|---|
   | JDBC | table `cosid`, `name = '{ns}.{name}'` | `select last_max_id from cosid where name = 'shop.order';` |
   | Redis | string `cosid:{ns.name}.adder` (the braces are part of the key) | `GET "cosid:{shop.order}.adder"` |
   | MongoDB | collection `cosid`, `_id = '{ns}.{name}'` | `db.cosid.findOne({_id: "shop.order"}).lastMaxId` |
   | ZooKeeper | node `/cosid/{ns}.{name}`, an 8-byte big-endian integer | `zkCli` cannot show it: read it with `plan` below |

   The read-only `cosid-migration plan` (step 2 of the runbook) also reads them all at once: its report lists the 4.x
   value of every segment.
3. **(Recommended) Seal by hand**: atomically add a large number to the 4.x value (for example `2^40` =
   `1099511627776`), then take `last_max_id = sealed value − 2^40`. Every fetch before the seal is counted, and a
   forgotten 4.x instance gets ranges far away from 5.0's. On a rollback 4.x continues from the larger value for each
   sealed key, still without repeats; without the seal, or for any new key 5.0 opened after the migration, a rollback
   needs one more step (see [Rollback](#rollback)).

   | 4.x backend | Seal (returns or reads back the sealed value) |
   |---|---|
   | JDBC | in one transaction: `update cosid set last_max_id = last_max_id + 1099511627776 where name = 'shop.order';` then `select last_max_id from cosid where name = 'shop.order';` |
   | Redis | `INCRBY "cosid:{shop.order}.adder" 1099511627776` |
   | MongoDB | `db.cosid.findOneAndUpdate({_id: "shop.order"}, {$inc: {lastMaxId: NumberLong("1099511627776")}}, {returnDocument: "after"})` |
   | ZooKeeper | no shell command does it; use the tool if you want a seal |

4. **Set `initial-offset = last_max_id + 1` on the matching 5.0 generator** (see the
   [generator configuration](../../reference/config/generators.md)). The share segment is the `default` generator.

   ```yaml
   cosid:
     namespace: shop
     generators:
       order:
         strategy: segment
         store: main
         initial-offset: 120001   # the 4.x last_max_id was 120000
   ```

5. **Start 5.0**.

Why it works: every 4.x fetch atomically moves `last_max_id` forward by a step, so it bounds every range any instance
reserved; 5.0's first id is `last_max_id + 1`.

::: warning `initial-offset` applies to new keys only
It is used only when 5.0 creates the key. Set it **before 5.0 first starts**; once 5.0 has issued ids for the key (a
trial run, say), it no longer has any effect: make sure the key does not exist in the 5.0 store yet.
:::

## Rollback

Stop every 5.0 instance of the namespace first: 4.x and 5.0 do not run side by side on the way back either.

- **Segments, sealed — existing keys only** (`apply` without `--no-seal-source`, or the manual seal): `apply` seals only
  the 4.x keys that existed in the 4.x store when it ran (listed in `apply-result.json`). Those keys can be reused by
  4.x as they are: the seal moved each of them up by the seal gap (2^40), above every id 5.0 issued from the key, as
  long as 5.0 reserved fewer than 2^40 ids on it. **Sealing does not protect keys that 5.0 created after `apply`** (see
  the next item).
- **New segment keys opened by 5.0 after `apply` (sealed or not)**: **do not start 4.x as it is** if 5.0 opened any new
  range key after migration — for example, a new day, month, or year period of a periodic (grouped) segment, or a plain
  segment that did not exist in the 4.x store at `apply` time (`--allow-new`, or a segment added later). None of those
  keys exist in the 4.x store, so `apply` never sealed them. When 4.x starts, it auto-initializes a missing key at its
  configured offset (`0` by default) and reissues ids 5.0 already issued in that period or segment; because `config`
  keeps the 4.x grouped text format, the reissued string ids collide directly.

  Before starting 4.x, check the 5.0 store for every range key of the namespace that was not already sealed in 4.x
  (`cosid_range` in JDBC/MongoDB, `cosid:{<ns>/*}` in Redis, `/cosid/range/<ns>/…` in ZooKeeper; see
  [backends](../backends/index.md)), read its 5.0 `next` value, and initialize the matching 4.x counter to **at least
  `next`** (or `next + sealGap`, for example `next + 1099511627776`):

  | 4.x backend | Initialize the missing 4.x counter (`<next>` ≥ 5.0 `next`, or `next + sealGap`) |
  |---|---|
  | JDBC | `insert into cosid (name, last_max_id, last_fetch_time) values ('shop.order@20261225', <next>, 0);` |
  | Redis | `SET "cosid:{shop.order@20261225}.adder" <next>` |
  | MongoDB | `db.cosid.insertOne({_id: "shop.order@20261225", lastMaxId: NumberLong("<next>"), lastFetchTime: NumberLong("0")})` |
  | ZooKeeper | no shell command does it: create the node `/cosid/shop.order@20261225` with the 8-byte big-endian value using a ZooKeeper client (Curator `create().creatingParentsIfNeeded().forPath(...)`), while every 4.x and 5.0 instance is stopped |

  Use the 4.x key name: `{ns}.{name}` for a plain segment (`{ns}.__share__` for the share, the original 4.x name before
  `--rename`, and its own 4.x namespace if it had one), or `{ns}.{name}@{groupKey}` for a periodic segment, with
  `{groupKey}` formatted in the **4.x `group.pattern`** (for example `20261225` for `yyyyMMdd`, or `261225` if 4.x used
  `yyMMdd`).
- **Segments, not sealed** (`apply --no-seal-source`, or a manual migration without step 3): **do not start 4.x as it
  is**. 4.x continues from its `last_max_id`, and 5.0 issued from `last_max_id + 1` on: 4.x would issue those ids
  again. Before starting 4.x, move each migrated 4.x value above everything 5.0 reserved on the key, for example by
  adding the seal gap now, with the commands of [the manual seal](#plain-segments):

  | 4.x backend | Move the 4.x value up |
  |---|---|
  | JDBC | `update cosid set last_max_id = last_max_id + 1099511627776 where name = 'shop.order';` |
  | Redis | `INCRBY "cosid:{shop.order}.adder" 1099511627776` |
  | MongoDB | `db.cosid.updateOne({_id: "shop.order"}, {$inc: {lastMaxId: NumberLong("1099511627776")}})` |
  | ZooKeeper | no shell command does it: write the 8-byte big-endian value of the node `/cosid/shop.order` with a ZooKeeper client (Curator `setData`), while every 4.x and 5.0 instance is stopped |

  Adding 2^40 is enough while 5.0 reserved fewer than 2^40 ids on the key; otherwise set the 4.x value to at least the
  largest id 5.0 reserved (or 5.0's `next`). Do it for every migrated key, the share (`{ns}.__share__`) and the migrated
  periodic keys included — and initialize any new key 5.0 opened after `apply` as described above.
- **Time-based ids**: wait until the last 5.0 ceiling has passed (the lease `ttl` plus `tolerance`, 31s by default)
  before starting 4.x again.
- **Friendly text of the CosIdGenerator**, where 5.0 ran in another zone than 4.x wrote in, a fixed offset or the zone of
  other servers (`--zone`): before starting 4.x, set `cosid.generator.zone-id` of every server to that one (`"+02:00"` in YAML, without the quotes in
  `.properties`). In its own zone 4.x is behind the texts 5.0 wrote whenever that zone is at a smaller offset (by an hour in
  winter, for most zones; by hours for servers further west), and would write them again. If you keep the zone, wait for that difference in addition.

## A shared CosIdGenerator namespace

- **A CosIdGenerator in a namespace of its own migrates once, before the services.** A 4.x deployment that sets
  `cosid.generator.namespace` to a namespace other than `cosid.namespace` shares the CosIdGenerator machine ids of that
  namespace across services. 5.0 keeps them in the named machine `cosid.machines.generator`:
  1. Migrate the shared namespace once: `plan --namespace <shared> --layout-config <a service's yaml>`, then `apply`. The
     plan puts the 5.0 slots at the top of the CosIdGenerator nodes by default (`--slot-offset` overrides it) and reports
     the headroom: how many more machine ids 4.x can hand out before they meet the 5.0 nodes (about a million with the
     4.x defaults). Nothing stops 4.x from using it up, so the plan records `guaranteed: false`. With an offset, 4.x keeps running
     and the services move one by one; do not grow 4.x beyond the offset meanwhile (`verify` checks it).
     `--slot-offset 0` migrates it at once, every service sharing it stopped.
  2. Migrate each service as usual; its `apply` refuses until step 1 is done, and `config` writes
     `cosid.machines.generator` and `machine: generator` on its cosid80.
  Every service sharing the namespace uses the same `bits`, `tolerance` and `slot-offset`. With friendly text also the same
  `zone`: `config` writes it per service, from its own `zone-id` or `--zone`, and nothing checks it. A slot that passes to a
  service whose zone is behind can repeat ids.
- **A snowflake in a namespace of its own migrates the same way.** A 4.x snowflake definition with a `namespace` other
  than `cosid.namespace` (`cosid.snowflake.provider.<name>.namespace`, or the share's) had its machine id distributed
  there, with its own `machine-bit`, often so that several services issue apart. 5.0 gives each such namespace a named
  machine, `cosid.machines.<namespace>` (characters other than letters, digits and `-` become `-`), and the snowflake
  `machine: <that name>`. Migrate the namespace once, as above, before each service: `plan --namespace <it>
  --layout-config <a service's yaml>`, then `apply`. Its slot bits default to the snowflake's `machine-bit`, which leaves
  no room for an offset: it migrates at once, every 4.x instance using it stopped (fewer `--slot-bits` leave room for
  `--slot-offset`). Each service's `apply` then refuses until it is done, and `config` writes the machine with the
  migrated slot parameters. (`config` of 5.0.0-rc.1 dropped such a namespace, and services that shared it issued the
  same ids.)

## A segment counter several services share

In 4.x, services that write one table take their ids from one counter: the same segment name in the same namespace, set
with `cosid.segment.provider.<name>.namespace` (or `cosid.segment.share.namespace`), whatever their own
`cosid.namespace`. A 5.0 segment has no namespace of its own: its key is `{cosid.namespace}/{name}`. Migrated with each
service, `shared.order` would become `svc-a/order` and `svc-b/order`, two counters that issue the same ids: grouped
segments from the next period on, plain ones at once without the seal (which sets them 2^40 apart). The stores do not
tell who takes ids from a counter, so `plan` warns, and `apply` and `config` refuse such segments until you decide:

- **No other service takes ids from it.** Pass `--confirm-exclusive <4.x namespace>` to `apply`, once per namespace: it says
  that no other service takes ids from the segments this configuration keeps there. `config` finds it in the result; with a
  result from a tool before 5.1.2, pass it to `config` too. The one exception is a service of the same `cosid.namespace`
  that you convert with the same `apply-result.json`: plan and apply once, then run `config` for each service. A plan for
  each can split the counter: the 4.x share is `default` for one service and `segment-share` for one whose snowflake share
  is enabled. Give `plan` and `apply` the `--layout-config` that has these definitions: `apply` refuses a counter that the
  plan did not read, confirmed or not, and `config` one that the result does not have, unless `--allow-new` names its
  generator.
- **Others do.** Migrate the namespace once on its own, and take every id from that one 5.0 namespace:
  1. Stop every 4.x service that takes ids from it.
  2. Write a 4.x configuration of the shared namespace: `cosid.namespace: shared`, the `cosid.segment.distributor` of the
     services, and every segment any of them keeps there, with `cosid.segment.share.enabled: false` unless the share is one of
     them. If `shared` is the `cosid.namespace` of one of the services, that is its own configuration with the missing
     definitions added.
  3. Run `plan --namespace shared --layout-config shared.yaml`, `apply`, `verify` and `config --input shared.yaml`:
     `shared.order` becomes `shared/order`, and nothing is to be confirmed. The output is a 5.0 configuration with
     `cosid.namespace: shared`.
  4. Take those definitions out of the 4.x configuration of each service, and migrate what is left as usual. Take the share
     out with `cosid.segment.share.enabled: false`: 4.x enables it by default, so deleting its block is not enough, and
     `config` then asks for a generator `default`, which `--allow-new` must not name here.
  5. In 5.0, take the ids from the generators of step 3 on `cosid.namespace: shared`; any number of runtimes on it count
     together. These are applications whose `cosid.namespace` is `shared`; or, in a service with generators of its own, a
     second `CosIdRuntime` that its code starts (kept out of the Spring beans, which expect one); or one application that
     issues for the others, such as [cosid-server](../server.md#issuing-ids-from-the-server).

If `verify` warns after 5.0 already runs, look for the same segment names in that namespace in the 4.x configuration of
every other service. Where one has them, both services can have issued the same ids since they moved to 5.0, unless both
were converted with this result. The tools of 5.0.0 to 5.1.1 split such a counter without a word.

## Ids in static code

4.x code often took ids anywhere with `DefaultIdGeneratorProvider.INSTANCE.getShare().generate()`. 5.0 has no global
singleton (D17): every runtime belongs to whoever started it. In its place:

1. **Inject the generator.** The `default` generator is the primary `IdGenerator` bean, and every generator is a bean of
   its own name (`@Qualifier("order") IdGenerator`). Most static calls sit in code that can take a bean instead.
2. **When it must be static** (an entity constructor, a static utility), keep the reference in a holder of your own,
   set once the context is up and cleared when it closes:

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

   Calls before the context started or after it closed fail rather than issue from a closed runtime. With two Spring
   contexts in one JVM (tests, parent and child contexts), each sets the holder: keep one holder per context, or none.
3. **Without Spring**, the code that calls `CosIdRuntime.start` holds the runtime (and closes it): pass it, or its
   generators, to where they are used.

## Artifacts and code

| 4.x | 5.0 |
|---|---|
| `cosid-spring-boot-starter` with Gradle feature variants | `cosid-spring-boot-starter` + `cosid-store-<backend>` |
| `cosid-spring-redis`, `cosid-jdbc`, `cosid-mongo`, `cosid-zookeeper` | `cosid-store-redis`, `-jdbc`, `-mongo`, `-zookeeper` |
| the proxy client / the proxy server | `cosid-store-remote` / the cosid-server image (new API only) |
| `cosid-jackson`, `cosid-mybatis`, `cosid-spring-data-jdbc`, `cosid-activiti`, `cosid-flowable`, `cosid-axon` | the same artifacts (D29), each depending on `cosid-core` and its library |
| `@AsString` of `cosid-jackson` | renamed attributes (`value` → `codec`, `radixCharSize` → `width`, …; see [Jackson](../integrations/jackson.md#from-4-x)); Jackson 3 only, Jackson 2 is not supported |
| `cosid-accessor` | `cosid-core` (`me.ahoo.cosid.accessor`) |
| `cosid-test` | `cosid-store-tck` |
| `cosid-dependencies` | `cosid-bom` |
| `cosid-sharding` | `cosid-sharding` (`ShardingRange` instead of Guava's `Range`) |
| Java 17 | **Java 21**, Spring Boot 4.1.2+ |

| 4.x API | 5.0 |
|---|---|
| `SnowflakeId`, `MillisecondSnowflakeId`, `SecondSnowflakeId`, `ClockSync*`, `StringSnowflakeId` | `IdGenerator` beans; `TimeBasedGenerator`, `Layout`, `ClockRegressionPolicy`; text through codecs |
| `SegmentId`, `SegmentChainId`, `DefaultSegmentId` | `SegmentGenerator` with a `BatchPolicy` |
| grouped segments, `generateGrouped` | `PeriodicSegmentGenerator`, `GroupedId` |
| `CosIdGenerator` (Radix62 / Friendly) | `cosid80` + `PartsCodec` |
| `IdConverter`s | `IdCodec`: `Radix`, `Friendly`, `DatePrefix`, prefix / suffix |
| `SnowflakeIdStateParser` | `Layout.unpack`, `Friendly.decode` |
| `IdGeneratorProvider`, `DefaultIdGeneratorProvider.INSTANCE`, the share | `CosIdRuntime`, the generator `default` ([in static code](#ids-in-static-code)) |
| `IdGeneratorProvider.set(name, generator)` | `strategy: custom` + `ref: <bean>` (`GeneratorSpec.Custom`), or `GeneratorSpec.Instance` in a `RuntimeSpecCustomizer` |
| `MachineIdDistributor`s, the guarder, `~/.cosid-machine-state` | `cosid.machine.leased` / `static` (see [the slot lease](../concepts/slot-lease.md)) |
| `IntegerIdGenerator`, `UncertaintyIdGenerator`, `LazyIdGenerator` | `IdGenerators.toInt`, `.uncertain`, `.lazy` |
| `IdGenerator.generateAsString()`, `idConverter()` | `runtime.stringGenerator(name)`, `runtime.text(name)`, `runtime.get(name, IdCodec.class)`. **The default text changed**: 4.x converted with radix 62, padded to 11 characters; a 5.0 spec without a codec is decimal. `config` writes the radix 62 codec for Spring users; in code, keep the 4.x text with `codec: [ { radix: { radix: 62, width: 11, pad-start: true } } ]` / `CodecSpec.Radix(62, 11, true)` |
| `@CosId` of `me.ahoo.cosid.annotation` | `@CosId` of `me.ahoo.cosid.accessor` |
| `CosIdEventListener` | `GeneratorListener` (`RuntimeOptions.listener`) |
| `Stat`, `Statistical` | `CosIdRuntime.describe()` (`GeneratorInfo`) |
| `UuidGenerator` (random UUIDv4) | `IdGenerators.uuid()`; for UUIDs ordered by time, `strategy: uuidv7` ([generators](../../reference/config/generators.md#uuidv7)) |
| `CosIdStoreProvider` | `StoreProvider` |
| `Customize*Properties` | `RuntimeSpecCustomizer` |
| Actuator DELETE of a generator | `cosid.generators.<name>.disabled: true` |
| `guarder.fail-fast: false` | not offered: it trades uniqueness for availability (P1) |
