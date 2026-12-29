# Machine Slot Lease

A time-based id packs `(time, slot, sequence)`. Two instances can never collide if they never issue **the same
timestamp on the same slot**. 4.x tried to approximate this by assigning each instance a slot ("machine id") and
relying on synchronized clocks, identical safe-guard durations across every instance, and timely local watermark
writes. CosId 5 drops every one of those assumptions.

## First principle: Window Invariant W

In CosId 5, a lease is not merely ownership of a slot—it is the exclusive right to issue **timestamps within a time
window** `(floor, ceiling]` on that slot:

```
Holder rule:  issue timestamp t (covering [t_ms, t_ms + unit - 1]) only if
              floor < t_ms  AND  t_ms + unit - 1 <= ceiling

Store rule:   for successive holders k and k+1 on the same slot,
              floor_(k+1) >= ceiling_k          (or >= max(floor_k, min(lastIssued_k, ceiling_k)) on clean release)
```

This is **Window Invariant W** (D22). The store enforces `next floor >= previous ceiling` in one atomic
compare-and-set per state change, and every generator checks `(floor, ceiling]` inside its critical section before
publishing each id. Because successive windows on a slot are strictly disjoint and each tenure's sequencer is strictly
monotonic, **uniqueness depends on no clock being right, no GC pause being short, and no network being fast**. Clocks
only govern *when* a lease expires so another instance may acquire the slot—that is availability, never safety.

```mermaid
sequenceDiagram
    participant A as Holder A (incarnation 1)
    participant S as SlotLeaseStore (slot 3)
    participant B as Holder B (incarnation 2)

    A->>S: acquire(slot 3, ttl=30s, tol=1s)
    S-->>A: fence=1, window=(0, 31s], next_floor=31s
    Note over A: Issues t in (0, 31s]
    A->>S: renew(fence=1) at ttl/3
    S-->>A: fence=1, window=(0, 41s], next_floor=41s
    Note over A: GC pause or crash past 41s (refuses any t > 41s)
    B->>S: acquire(slot 3) after expiresAt
    S-->>B: fence=2, window=(41s, 72s], next_floor=72s
    Note over B: Waits until t > 41s, then issues in (41s, 72s]
```

| Event | Effect | Uniqueness |
|---|---|---|
| Host clock runs ahead of the store by more than `tolerance` | generator hits `ceiling` early and waits up to `regression.waitUpTo` for renewal (then `SlotWindowExceededException`) | kept |
| Host clock runs behind the store | new holder waits longer to pass `floor` | kept |
| Store clock jumps (failover, NTP) | leases expire earlier or later | kept: `floor` and `ceiling` only increase |
| Process freezes past expiry (GC pause, VM suspend) | upon resuming, its timestamps exceed `ceiling` and issuance is refused | kept |

## The lease model

```java
public final class SlotLease {       // built with SlotLease.builder(); toBuilder() derives another
    String namespace();
    int slot();
    Owner owner();
    long fence();                    // +1 on acquire, takeover, release; unchanged by renew
    long expiresAt();                // store clock, ms: when another holder may take the slot
    long floor();                    // ms, exclusive: issued timestamps must satisfy t > floor
    long ceiling();                  // ms, inclusive: issued timestamps must satisfy t + unit - 1 <= ceiling
    long storeNow();                 // store clock at the write that produced this lease
    public static Builder builder();
    public Builder toBuilder();
}

public record Owner(String key, UUID incarnation) {}

public sealed interface AcquireResult {
    final class Acquired implements AcquireResult {
        SlotLease lease();
        AcquireReason reason();      // IDEMPOTENT, PREFERRED, STICKY, LOWEST
        boolean duplicateOwnerKey();
    }
    record Exhausted(long earliestExpiresAt) implements AcquireResult {}
}

public interface SlotLeaseStore extends AutoCloseable {
    AcquireResult acquire(String namespace, Owner owner, int limit, Duration ttl, Duration tolerance,
                          int slotOffset, OptionalInt preferredSlot);
    Optional<SlotLease> renew(SlotLease lease, Duration ttl, Duration tolerance);
    boolean release(SlotLease lease, long lastIssued);
}
```

- `ceiling = expiresAt + tolerance`. `tolerance` (default `1s`, D20) is how far past the store's expiry a holder may
  still issue. It only trades availability: a larger `tolerance` absorbs more clock skew, while a crashed holder's slot
  remains idle for longer.
- The **owner key** is the logical identity (`host:port` or `host:pid` by default, or configured via `owner-key`). The
  **incarnation** is a fresh UUID per `LeaseKeeper` start (unique per namespace even within one JVM). A live lease of
  the same key but a different incarnation is **never** taken over: the new process acquires another slot and reports
  `onDuplicateOwnerKey`. 4.x reclaimed the slot immediately and could issue duplicates for up to a minute.

### Choosing a slot

Each attempt is an atomic conditional update of a single slot; the order is best-effort preference:

1. the slot this `(key, incarnation)` already holds: idempotent retry (fence unchanged);
2. `preferred-slot` if free or expired (for example, a StatefulSet pod ordinal);
3. a free or expired slot whose last owner had the same key ("sticky", replacing 4.x's never-expiring *stable* lease);
4. the lowest free or expired slot below `2^bits`;
5. none available: `Exhausted(earliestExpiresAt)`.

### Store-side state transitions

| Operation | CAS condition | State update |
|---|---|---|
| `acquire` | slot is free (`owner == null`) or expired (`expiresAt < now`) | `fence + 1`; `floor = next_floor`; `expiresAt = now + ttl`; `ceiling = max(expiresAt + tolerance, floor)`; `next_floor = ceiling` |
| `renew` | `owner.incarnation` and `fence` match | `expiresAt = max(expiresAt, now + ttl)`; `ceiling = max(ceiling, expiresAt + tolerance)`; `next_floor = ceiling`; `fence` unchanged (replayed renewals remain idempotent) |
| `release` | `owner.incarnation` and `fence` match | `owner = null`; `expiresAt = now`; `next_floor = max(floor, min(lastIssued, ceiling))`; `fence + 1` |

A clean release passes the exact `lastIssued` timestamp to `next_floor` and clears `owner`, so the next holder can
take the slot immediately and start right after the last issued millisecond.

## LeaseKeeper

Each **started leased machine** (the default machine and every referenced [named machine](#named-machines)) runs its
own `LeaseKeeper` (D18, D37) with its own incarnation. Every time-based generator selecting that machine shares its
`SlotHandle`, reading its current `SlotBinding` via one volatile read per id.

- Renewals run every `ttl/3` on an asynchronous executor (the runtime's virtual-thread executor by default), scheduled
  by monotonic elapsed time so wall-clock steps do not delay renewals. Failed renewals back off exponentially from
  `100ms` up to `ttl/6`; generators continue issuing until `ceiling`.
- If a generator reaches `ceiling` while renewals are delayed, it waits outside its lock up to `regression.waitUpTo`
  (firing `onWindowExceeded`), then throws `SlotWindowExceededException`.
- If a renewal discovers the lease was lost (empty return), the old `SlotBinding` is invalidated immediately
  (generators fail fast with `SlotLostException`) and the keeper acquires a fresh slot with a new window and
  incremented `generation`.
- At startup, an exhausted namespace is retried until `acquire-timeout` (default `ttl`; `0` tries once, D42). Past it,
  startup fails. During operation, re-acquisition keeps retrying while generators fail fast.
- `storeNow` is compared with the local clock at the midpoint of each acquire/renew call. Skew exceeding `tolerance/2`
  fires `onClockSkew` (observability only, never a safety check).
- **There is no switch to keep issuing after a lease is lost** (P1): under any distributed model, that can produce
  duplicates.

Shutdown is strictly ordered: each generator transitions to a closed state and reports its exact `lastIssuedMillis()`,
then each machine releases its lease with the maximum `lastIssued` of its own generators (named machines in reverse
start order, then the default machine), then stores and runtime-owned executors close.

## Defaults

| Setting | Default | Notes |
|---|---|---|
| `ttl` | `30s` | a crashed instance's slot becomes reusable after at most `30s` (+ `tolerance`) |
| renewal interval | `ttl/3` | scheduled on monotonic elapsed time |
| `tolerance` | `1s` | namespace-wide (D20): the namespace records `{limit, tolerance, slotOffset}`, and mismatched values fail with `NamespaceMismatchException` |
| `bits` | `10` | `1024` slots; must satisfy `slot-offset + 2^bits <= 2^node-bits` |
| `acquire-timeout` | `ttl` | startup wait while all slots are held; `0` tries once (D42) |
| `slot-offset` | `0` | see [Slot offset](#slot-offset) |

## Static slots

When the deployment already guarantees a unique slot (a fixed host number or StatefulSet ordinal), `machine.static`
(`StaticSlot`) skips the store and obtains its time window from a local file:

```yaml
cosid:
  machine:
    static:
      slot: ${POD_ORDINAL}
      state-file: /var/lib/cosid/state   # persists ceiling across restarts
      ahead: 10s
```

- Before issuing the first id, `StaticSlot` writes `ceiling = max(floor, now + ahead)` (minimum `ahead` is `2ms`,
  default `10s`) to `state-file` and fsyncs it. Whenever less than `ahead/2` remains, a background task writes and
  fsyncs the next ceiling before raising it in memory.
- On restart, `floor = max(persisted ceiling, not-before)`: a crash followed by a clock jump backwards cannot repeat an
  id. On clean shutdown, `close(lastIssued)` writes `max(floor, min(lastIssued, ceiling))` so the next start begins
  right after the last issued timestamp.
- **Without `state-file`, there is no protection against a clock regression across a restart.** Always mount a
  persistent `state-file` in production. Two static machines in the same runtime may not share the same `state-file`.
- `not-before` supplies the floor before `state-file` exists; the migration tool writes it (W in the
  [migration guide](../migration/from-4x.md)).

## Named machines

A runtime has one default machine (`cosid.machine`) and any number of named machines (`cosid.machines.<name>`, or
`RuntimeSpec.Builder.machine(name, spec)` in code, D37). Each holds a slot in its own namespace; a time-based generator
selects one with `machine: <name>`. Rules:

- Every started machine must have a distinct namespace; the name `default` is reserved for `cosid.machine`.
- Only machines selected by at least one enabled time-based generator start, and only their stores open.
- Machines start in deterministic order (the default machine first, then named machines by name) and release in reverse
  order, each reporting the maximum `lastIssued` of its own generators.
- Metrics carry a `machine` tag (`default` or the named machine's name) and the health indicator lists every started
  machine ([monitoring](../operations/monitoring.md)).

### Slot offset

`leased.slot-offset` (default `0`) shifts the node written into ids: **node = slot-offset + slot**. The store still
manages slots in `[0, 2^bits)`; only the encoded node shifts. Every generator on the machine must satisfy
`slot-offset + 2^bits <= 2^node-bits`. The namespace metadata records `{limit, tolerance, slotOffset}` (older metadata
without `slotOffset` reads as `0`), and any runtime with different values fails startup with
`NamespaceMismatchException`.

The offset leaves lower node numbers untouched so 4.x instances (using machine ids below the offset) and 5.0 instances
can issue concurrently during a [rolling migration](../migration/from-4x.md). Once used in a namespace, never change
it.

## Ids unique across services

Ids of one service are isolated by its own namespace. For ids that must be unique **across** services (for example, a
`cosid80` token or an id several services write into a shared table), configure a shared named machine in a common
namespace:

```yaml
# Identical in every service sharing the global ids
cosid:
  namespace: ${spring.application.name}   # default machine and segments remain per-service
  stores:
    cache: { type: redis, options: { uri: "redis://redis:6379" } }
  machine:
    leased: { store: cache }
  machines:
    global:
      namespace: global-ids
      leased: { store: cache, bits: 12 }   # 4096 slots: peak pods across all services, rolling surge included
  generators:
    token: { strategy: cosid80, machine: global }
```

- Every service sharing `global-ids` must configure the same store, `bits`, `tolerance`, and `slot-offset`; the first
  instance records them in namespace metadata, and any differing configuration fails startup.
- With `friendly` text, every service must also set the **exact same fixed-offset `zone`**. Nothing checks this across
  services, and a slot moving to an instance whose zone is behind can repeat text ids
  ([why](layout-and-codecs.md#friendly-text-and-daylight-saving-time)).
- Size `bits` for the combined peak pod count of all participating services, including rolling-update surge (`cosid80`
  offers 20 node bits, leaving generous headroom).
- A scoped `cosid-server` bearer token must allow both the service namespace and the shared namespace.
- Non-JVM clients, or low-volume services, can call `cosid-server`'s `/ids` endpoints instead of holding a slot lease
  of their own ([cosid-server](../server.md)).
