# FAQ

**Is 5.0 compatible with 4.x?**
No (D1): neither the Java API, the `cosid.*` configuration, nor the store formats are compatible. The offline
[migration tool](../migration/from-4x.md) moves data and configuration once; 4.x and 5.0 never run side by side in the
same namespace.

**Will IDs continue after a migration, or jump?**
They continue monotonically past 4.x. 5.0 keeps the 4.x default layout and epoch (D16), segments start past the 4.x
maximum (`lastMaxId + 1 + gap`), and time-based IDs start after the migration floor `W`.

**Do host clocks have to be synchronized?**
Not for uniqueness: uniqueness rests solely on the store-side monotonic time-window invariant (D22). Clock skew affects
availability: a host running ahead of the store by more than `tolerance` pauses near its window ceiling, and a host
running behind waits longer to pass a new slot floor. Run NTP on all hosts and stores anyway.

**What happens if my process freezes for a minute?**
When it resumes, its timestamps exceed the window ceiling: time-based generators refuse to issue
(`SlotWindowExceededException` or `SlotLostException`) until the lease is renewed or a new slot is acquired. Meanwhile,
another instance may safely take the expired slot with a window starting strictly after the frozen instance's ceiling.

**Can I keep issuing IDs while the store is down?**
Segments: until held IDs and prefetched ranges run out—roughly `lookahead` (default `1s`) of traffic; a larger
`lookahead` buys more runway. Time-based generators (`snowflake`, `cosid80`): until the window ceiling, roughly
`ttl − ttl/3 + tolerance` (about `21s` with default `30s` TTL and `1s` tolerance) after the last successful renewal.
There is no option to keep issuing after a lost lease (P1).

**Why are there gaps in my segment IDs?**
Gaps are allowed; duplicates are never allowed (D19). Restarts, timed-out waits, and `range-ttl` expirations discard
unused tail ranges.

**How many instances can share a namespace?**
Up to `2^bits` concurrent instances for leased time-based slots (`1024` by default, `bits: 10`), including surge and
recently killed pods. Segment generators do not consume slots.

**Can I delete a generator at run time?**
No (D17): the generator set is fixed at startup. Mark a generator `disabled: true` (D24), or adjust the spec via a
`RuntimeSpecCustomizer` before the runtime starts.

**How do I remove old periodic segment keys?**
Offline only (D23): stop every 5.0 instance of the namespace, preview with
`cosid-migration purge --to … --namespace … --before 20250101 --dry-run`, then delete with `--confirm-stopped`.
Runtime code seals old periods and never deletes keys.

**Which store should I choose?**
JDBC if you already run a relational database (transactional, zero extra infrastructure). ZooKeeper if you already
operate a ZooKeeper ensemble. Redis for lowest latency when its [durability precondition](../backends/redis.md#durability)
is satisfied. MongoDB on a replica set with `writeConcern: majority`. `cosid-server` (`remote` store) when services
should not hold database credentials directly or non-JVM clients need `/ids`.
