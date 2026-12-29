# Production Checklist

Uniqueness in CosId 5 relies on store-side monotonic range counters and slot time windows, not on host clocks or
in-memory state. Availability depends on store reachability, slot headroom, and clean pod lifecycles.

## Pre-flight checklist

- [ ] **Pick the store for the durability guarantee you need.** Use JDBC or ZooKeeper where uniqueness must survive any
  failover. Use Redis only when [its durability precondition](../backends/redis.md#durability) holds (single node with
  AOF `appendonly yes` + `appendfsync always`, or replicas with `options.wait` set to cover **every** replica—note that
  default `wait=auto` only issues `WAIT 1`—plus `maxmemory-policy noeviction`). Use MongoDB on a replica set with
  `writeConcern: majority` (the default).
- [ ] **Meet the store's minimum supported version** (MySQL 8.4, MariaDB 10.11, PostgreSQL 15, SQL Server 2019,
  Redis 7.0, MongoDB 6.0 on a replica set, ZooKeeper 3.8). Older versions are
  [measured, not supported](../backends/index.md#supported-versions-and-measured-compatibility).
- [ ] **Create the schema ahead of time** (`schema-<dialect>.sql`). Reserve `initSchema: true` for development.
- [ ] **Assign one namespace per application**, identical on every instance. Instances sharing a namespace share its
  slots and range keys and must configure identical `bits`, `tolerance`, and `slot-offset` (a mismatch fails startup
  with `NamespaceMismatchException`).
- [ ] **Size machine slot bits for peak concurrency**: `2^bits` must cover maximum replicas plus rolling-update surge
  plus pods killed within the last `ttl + tolerance` (31 s by default). Enforce
  `slot-offset + 2^bits ≤ 2^layout.nodeBits` (with default `slot-offset: 0`: `bits ≤ 10` for `SNOWFLAKE_*`, `bits ≤ 3`
  for `JS_SAFE_*`, `bits ≤ 20` for `COSID_80`).
- [ ] **Harden static slots (`cosid.machine.static`).** The deployment must guarantee slot exclusivity on its own, and
  `state-file` must live on a persistent volume. Without `state-file`, a clock regression across a restart can repeat
  IDs.
- [ ] **Align timeouts**: keep `cosid.stores.<name>.timeout` ≤ `reserve-timeout` of every segment generator using that
  store (defaults: `2s` and `3s`; startup rejects violations).
- [ ] **Run NTP on both hosts and stores.** Clock skew never breaks uniqueness (D22), but a host running ahead of the
  store by more than `tolerance` pauses near the window ceiling, and a host running behind waits longer to pass a new
  slot floor.
- [ ] **Harden `cosid-server`**: configure bearer tokens (at least 16 characters each; auth is on by default) with
  per-client `namespaces` / `key-prefixes`, terminate TLS in front of it, run at least two replicas, and keep Actuator
  on `server.port` (a separate `management.server.port` is refused while auth is on).
- [ ] **Wire metrics, alerts, and health probes.** Scrape `cosid.*` meters (see [Metrics and Health](monitoring.md))
  and expose `/actuator/health` to the orchestrator. Include `cosid` in the application's readiness probe group, never
  in liveness.
- [ ] **Shut down gracefully (`SIGTERM`, not `SIGKILL`).** A clean `CosIdRuntime.close()` releases each leased slot
  with the exact last issued timestamp (so the next holder starts immediately after it) and fsyncs the exact timestamp
  to a static slot's `state-file`. A hard kill delays slot reuse by up to `ttl + tolerance`.
- [ ] **On Kubernetes**: verify probes, slot budget, `NetworkPolicy`, and `terminationGracePeriodSeconds` in
  [Kubernetes](kubernetes.md).

## Alerting runbook

| Signal | Invariant / Failure Mode | Deterministic Action |
|---|---|---|
| Health `cosid` is `DOWN` | A started machine lost its lease (`lost: true`) or its slot binding is invalid; time-based generators fail fast with `SlotLostException` | Inspect `/actuator/health/cosid` (`lastRenewError`, `renewFailures`) and store reachability; verify pod is removed from Service via readiness probe until the keeper re-acquires a slot |
| Health `cosidServerStore` is `DOWN` (`cosid-server`) | Backing store failed the `cosid-server/readiness` reserve probe (2 s timeout) | Check `error` detail on `/actuator/health/readiness` and backing store health; readiness probe stops routing calls to this replica |
| `cosid.machine.lease.renew.failures` rising | Store unreachable, slow, or rejecting writes; time-based IDs still issue until the window ceiling | Check store latency, connection pool, and `cosid.store.timeouts{operation="renew"}`; restore store before `cosid.machine.window.remaining` reaches 0 |
| `cosid.machine.window.remaining` approaching `0` | Renewals are not landing; time-based generators are about to throw `SlotWindowExceededException` | Prioritize store recovery immediately; if `cosid.machine.clock.skew` is also high, check host NTP |
| `cosid.machine.clock.skew` beyond `tolerance / 2` | Host clock diverges from store clock; risks pauses near the window ceiling or long waits after acquisition | Repair NTP synchronization on the affected host or store node; do not raise `tolerance` arbitrarily without re-sizing shutdown/failover expectations |
| `cosid.segment.refill.failures` rising | Range reservations are failing; callers get `RangeUnavailableException` once held IDs (`lookahead`) drain | Inspect the `error` tag and store logs; check `cosid.store.timeouts{operation="reserve"}` and database/Redis availability |
| `cosid.store.timeouts` rising | Store calls exceed `cosid.stores.<name>.timeout` (`reserve`, `seal`, `acquire`, `renew`, `release`) or callers wait past `reserve-timeout` (`reserve-wait`) | Inspect store I/O saturation, slow queries, or Redis `WAIT` replica lag; verify `timeout ≤ reserve-timeout` |
| `cosid.machine.owner.duplicates` > `0` | Two live runtimes share the same `owner-key` (defeats sticky/preferred slot reuse; uniqueness is unaffected) | Set a unique `cosid.machine.leased.owner-key` per instance (e.g. pod name or distinct `host:port`) |
| `cosid.clock.backwards{action="fail"}` > `0` | Host clock stepped backward further than `regression.wait-up-to` (default `1s`); callers received `ClockBackwardsException` | Investigate host hypervisor/NTP clock step; check whether NTP is stepping instead of slewing |
| `cosid.server.call.rejections` > `0` | `busy`: blocking pool full (HTTP `503`); `too_many_keys` / `too_many_namespaces`: client key cap hit (HTTP `429`) | For `busy`, inspect backing store latency and scale `cosid-server` replicas or `cosid.server.blocking`; for `429`, identify misbehaving/dynamic-key clients or adjust `cosid.server.limits` |

## Upgrades and restarts

5.x instances are stateless apart from their lease: rolling restarts need no coordination. A restarted instance usually
reclaims its previous slot (sticky choice). With `preferred-slot` (such as a StatefulSet ordinal) it tries that slot
first. During a rolling surge, extra instances take other free slots.

One configuration change **does** require a stop-the-world cutover: changing the `zone` of `friendly` text for a
`cosid80` generator or for a `snowflake` generator whose IDs are stored only as text. Stop every instance running the old
zone before starting the first instance on the new fixed offset. An old-zone instance that starts later, or loses its
lease and acquires a slot freed by a stopped new-offset instance, can repeat IDs from the last hour (or more hours if
hosts ran in different zones) unless the old zone happens to match the new offset at that moment. Do not run a canary on
the new offset, and keep the new offset if you roll back
([which offset to choose and why](../../reference/config/generators.md#the-zone-of-friendly)).

Upgrading from 4.x is never a rolling upgrade: 4.x and 5.0 never share a namespace. Follow the
[4.x → 5.0 migration guide](../migration/from-4x.md).
