# Troubleshooting

Use this runbook to map an error message, exception, or metric back to the violated invariant and take a deterministic
recovery action.

## Start-up failures

| Error / Message | Root Cause | Deterministic Action |
|---|---|---|
| `Invalid cosid.* configuration:` / `Invalid RuntimeSpec of namespace ...:` | Startup validates the entire spec and reports every violation at once (unknown store, missing `strategy`, invalid `codec` item, duplicate machine namespace, …) | Fix every bullet listed in the message; no partial runtime is started |
| `Unknown cosid.* keys [...]` | A configuration key bound to nothing (typo, obsolete 4.x key, or a dotted map entry name without brackets) | Fix the key spelling or remove the 4.x key; quote dotted generator/machine/store names in YAML as `"[orders.Order]"` |
| `time-based generators [...] need a machine slot` | A `snowflake` or `cosid80` generator is enabled without `cosid.machine` (or its chosen `cosid.machines.<name>`) | Declare `cosid.machine.leased` or `cosid.machine.static` (or the referenced named machine) |
| `the layout has N node bits, fewer than ...` | `slot-offset + 2^bits > 2^layout.nodeBits`: the layout cannot encode every slot the machine may receive | Lower machine `bits` (`≤ 3` for `JS_SAFE_*`, `≤ 10` for `SNOWFLAKE_*`), lower `slot-offset`, or widen `node-bits` |
| `store [...] timeout ... exceeds batch.reserveTimeout ...` | A caller performing an inline refill is bounded by the store timeout, which cannot exceed `reserve-timeout` | Keep `cosid.stores.<name>.timeout` ≤ each segment generator's `reserve-timeout` (defaults `2s` and `3s`) |
| `the epoch ... is in the future` | Layout `epoch` is later than the host's current clock; the sequencer would treat every call as a clock regression | Correct the layout `epoch` or fix the host system clock |
| `NamespaceMismatchException` | The namespace already exists in the store with different `{limit, tolerance, slotOffset}` metadata | Align `bits`, `tolerance`, and `slot-offset` across every instance sharing that namespace, or use a new namespace |
| `No slot acquired in namespace [...] within ...` | All `2^bits` slots are held (or the store failed) for the full `acquire-timeout` (default `ttl`, `30s`) | Verify store connectivity; if slots are exhausted, wait for crashed leases to expire (`ttl`), stop stale pods, or size `bits` larger in a new namespace; ensure Kubernetes `startupProbe` exceeds `acquire-timeout` |
| `a cosid80 id is only its text, but friendly text has no offset` | The `friendly` codec zone (or system zone) has future backward clock transitions (DST), which can repeat text IDs | Switch all instances together to a fixed offset not behind any host that issued IDs ([choosing the offset](../../reference/config/generators.md#the-zone-of-friendly)) |
| Bean name collision | A generator name collides with an existing Spring bean | Rename the generator or the conflicting bean |
| `cosid-server refuses to start without authentication` / token error | No token/client configured without `allow-anonymous: true`, a token is shorter than 16 characters, duplicates another token, or contains an unresolved `${...}` placeholder | Provide unique tokens ≥ 16 characters via `cosid.server.auth.tokens` or `clients`, or (trusted networks only) set `allow-anonymous: true` |
| `cosid-server refuses management.server.port=...` | Moving Actuator to its own port bypasses `AuthFilter`, exposing `/actuator/cosid` without authentication | Remove `management.server.port` so Actuator stays on `server.port` (health endpoints remain public via `public-paths`) |

## Runtime failures

| Symptom / Exception | Observable Metric / Health | Root Cause & Deterministic Action |
|---|---|---|
| `SlotWindowExceededException` | `cosid.machine.window.exceeded`, `cosid.machine.window.remaining` ≤ 0, `cosid.machine.lease.renew.failures`, `cosid.machine.clock.skew` | Generator hit its window ceiling before a renewal landed (store unreachable/slow, process GC pause, or host clock ahead of store by more than `tolerance`). Restore store connectivity and fix host NTP |
| `SlotLostException` | `cosid.machine.lease.lost`, health `cosid` = `DOWN` | Lease expired during a long pause/partition or was taken after expiry. `LeaseKeeper` automatically retries acquisition; keep readiness probe tied to `cosid` so traffic drains until a new slot is acquired |
| `ClockBackwardsException` | `cosid.clock.backwards{action="fail"}` | Host clock stepped backward more than `regression.wait-up-to` (default `1s`). Investigate NTP stepping or hypervisor clock drift; configure NTP to slew rather than step |
| `RangeUnavailableException` | `cosid.segment.refill.failures{name,error}`, `cosid.segment.held` = 0 | Held ranges drained while refill failed or exceeded `reserve-timeout`. Inspect the `error` tag and store logs; verify store availability and `lookahead` headroom |
| `StoreTimeoutException` | `cosid.store.timeouts{store,operation}` | A store call exceeded `cosid.stores.<name>.timeout` (`reserve`, `seal`, `acquire`, `renew`, `release`) or refill waiters exceeded `reserve-timeout` (`reserve-wait`). Diagnose store latency, locks, or network stalls |
| `RangeSealedException` | `cosid.segment.refill.failures` | A `periodic-segment` generator requested a past period already sealed after `seal-after`. Fix the lagging host clock (NTP) |
| `RangeExhaustedException` / `TimeOverflowException` | — | Segment counter reached `Long.MAX_VALUE`, or time-based layout exhausted its `time-bits` horizon. Move to a new key/namespace or wider layout |
| `GeneratorDisabledException` | `GET /actuator/cosid/{name}` shows `disabled: true` | Generator is configured with `disabled: true` (D24). Remove `disabled: true` or stop calling the disabled generator |
| First ID after startup blocks | Startup latency | Expected: a new slot holder waits until its clock passes the slot's `floor` (previous holder's `ceiling`, or `W` right after 4.x migration, at most about `source-skew` = 10 s). Check NTP if the wait is longer |
| Duplicate owner key warning | `cosid.machine.owner.duplicates` > 0, `onDuplicateOwnerKey` | Two live processes derived the same `owner-key` (e.g. two runtimes on one `host:port` or copied config). Uniqueness holds (each gets its own slot), but sticky/preferred reuse breaks; assign distinct `owner-key` values |
| Gaps in segment IDs | — | Expected by design (D19): restarts, timeouts, and `range-ttl` discard unused tail IDs; duplicates never occur |
| `cosid-server` returns `503` or `429` | `cosid.server.call.rejections{reason}` | `503` (`busy`, `Retry-After: 1`): blocking pool saturated—check backing store latency and scale replicas or `cosid.server.blocking`. `429` (`too_many_keys` / `too_many_namespaces`): client hit key caps—audit dynamic key usage or tune `cosid.server.limits` |

## Redis

- **`RedisStoreException` on `WAIT` (fewer replicas acknowledged):** fewer replicas acknowledged the write within
  `timeout`. The outcome is unknown and the caller retries. Persistent failures indicate a down or lagging replica:
  restore replication, or lower `options.wait` consciously knowing the failover risk.
- **`RedisStoreException` (`The connection to Redis was lost before WAIT ...`):** the physical connection dropped before
  `WAIT` completed, so replica count is not the cause. Check network stability, idle connection timeouts, and failovers,
  and leave `options.wait` unchanged.
- **Standalone / Sentinel `READONLY` replies or consecutive timeouts:** for connections managed via `RedisClient` or
  `options.uri`, CosId automatically closes and lazily replaces the pinned connection on a `READONLY` reply, on 3
  consecutive command timeouts, or on connection failure (and configures `TCP_USER_TIMEOUT` on store-owned clients when
  Lettuce's native `epoll`/`io_uring` transport is available). If resets recur, verify Redis primary/Sentinel failover
  health.
- **Shared `StatefulRedisConnection` fails at open when replicas exist:** `WAIT` counts writes per physical connection
  and cannot run safely on a shared connection. Provide a `RedisClient` (or `options.uri`) so the store owns its
  connection.
- **Redis Cluster `wait=auto` fails at open with mixed primaries:** `wait=auto` refuses a cluster where some primaries
  have replicas and others have none. Give every primary at least one replica or configure `options.wait` explicitly.

## Collecting diagnostics

- `GET /actuator/cosid` — inspect every generator's layout, slot, window, batch size, and held IDs.
- `GET /actuator/health/cosid` — inspect each machine's lease, `expiresInMillis`, `windowRemainingMillis`,
  `renewFailures`, and `lastRenewError`.
- `GET /actuator/health/readiness` (on `cosid-server`) — check `cosidServerStore` backing-store reachability.
- Set logger `me.ahoo.cosid` to `DEBUG` for detailed lease, refill, and store traces.
