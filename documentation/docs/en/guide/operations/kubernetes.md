# Kubernetes

This runbook shows how to deploy CosId 5 on Kubernetes: where IDs are generated, who owns slots and ranges, how to size
slot pools, how probes align with `acquire-timeout`, how StatefulSets handle slot identity, and how pods terminate
without losing or repeating IDs.

## Recommended architecture

```
┌──────── namespace shop ─────────┐      ┌──────── namespace cosid ────────┐
│ order-service pods              │      │ cosid-server pods (2+)          │
│   CosIdRuntime (in process)     │      │   stateless, ClusterIP Service  │
│   segment / snowflake / cosid80 │─────▶│   /ranges:*  /slots:*           │──▶ MySQL / Redis /
│   store: remote                 │ HTTP │                                 │    MongoDB / ZooKeeper
│ payment-service pods  ...       │─────▶│                                 │
└─────────────────────────────────┘      └─────────────────────────────────┘
```

- **IDs are generated in-process inside business pods** by each pod's `CosIdRuntime`. Issuing an ID requires zero
  network calls: segment generators draw from locally held ranges, and time-based generators issue inside their leased
  slot window.
- **`cosid-server` is the stateless authority over leases and ranges.** Business pods connect via the `remote` store;
  `cosid-server` delegates each primitive call to the backing store. Run it as a stateless Deployment with two or more
  replicas. Only `cosid-server` holds database credentials; business pods need none.
- **Each Deployment leases slots dynamically** (`cosid.machine.leased`): a pod acquires a free slot on startup and
  releases it on shutdown, requiring no fixed pod identity.
- **Cross-service globally unique IDs** use a [named machine](../concepts/slot-lease.md#named-machines) in a shared
  namespace (`cosid.machines.<name>.namespace`); each service keeps its own namespace for everything else.

Business pods can also talk to a store directly (`type: jdbc`, `redis`, `mongo`, `zookeeper`) without `cosid-server`.
Use `cosid-server` when many services share one store, when database credentials should not be distributed to every
workload, or when non-JVM clients call `/ids`.

## Deploying `cosid-server`

The example below backs `cosid-server` with MySQL and enables **anonymous mode**, which is safe only inside a trusted
cluster network (see [trusted networks](../server.md#trusted-networks-without-tokens)): a `ClusterIP` Service never
exposed externally plus a `NetworkPolicy` admitting only labeled application namespaces. To enforce bearer tokens
instead, remove `COSID_SERVER_AUTH_ALLOW_ANONYMOUS` and inject `COSID_SERVER_AUTH_TOKENS_0` (at least 16 characters)
from a Secret.

```yaml
apiVersion: v1
kind: Secret
metadata: { name: cosid-server-db, namespace: cosid }
stringData:
  url: jdbc:mysql://mysql.db.svc:3306/cosid_db
  username: cosid
  password: change-me
---
apiVersion: apps/v1
kind: Deployment
metadata: { name: cosid-server, namespace: cosid }
spec:
  replicas: 2
  selector: { matchLabels: { app: cosid-server } }
  template:
    metadata: { labels: { app: cosid-server } }
    spec:
      terminationGracePeriodSeconds: 30
      containers:
        - name: cosid-server
          image: ahoowang/cosid-server:__COSID_VERSION__
          ports: [ { name: http, containerPort: 8688 } ]
          env:
            - { name: COSID_STORES_MAIN_TYPE, value: jdbc }
            - { name: COSID_STORES_MAIN_TIMEOUT, value: 2s }
            - { name: COSID_STORES_MAIN_OPTIONS_URL, valueFrom: { secretKeyRef: { name: cosid-server-db, key: url } } }
            - { name: COSID_STORES_MAIN_OPTIONS_USERNAME, valueFrom: { secretKeyRef: { name: cosid-server-db, key: username } } }
            - { name: COSID_STORES_MAIN_OPTIONS_PASSWORD, valueFrom: { secretKeyRef: { name: cosid-server-db, key: password } } }
            - { name: COSID_SERVER_AUTH_ALLOW_ANONYMOUS, value: "true" }
            - { name: SERVER_SHUTDOWN, value: graceful }
          # Liveness never touches the store; readiness probes it via cosidServerStore (2s timeout, 1s reuse).
          livenessProbe:
            httpGet: { path: /actuator/health/liveness, port: http }
            periodSeconds: 10
          readinessProbe:
            httpGet: { path: /actuator/health/readiness, port: http }
            periodSeconds: 5
            failureThreshold: 2
          lifecycle:
            preStop: { sleep: { seconds: 5 } }   # allow Service endpoints to drain before rejecting traffic
          resources:
            requests: { cpu: 250m, memory: 512Mi }
            limits: { memory: 512Mi }
---
apiVersion: v1
kind: Service
metadata: { name: cosid-server, namespace: cosid }
spec:
  type: ClusterIP
  selector: { app: cosid-server }
  ports: [ { name: http, port: 8688, targetPort: http } ]
---
# Admit only application namespaces carrying label cosid-client=true.
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata: { name: cosid-server, namespace: cosid }
spec:
  podSelector: { matchLabels: { app: cosid-server } }
  policyTypes: [ Ingress ]
  ingress:
    - from: [ { namespaceSelector: { matchLabels: { cosid-client: "true" } } } ]
      ports: [ { port: 8688 } ]
```

Create database tables ahead of time from the [schema files](../backends/jdbc.md#schema) (`initSchema` is for
development only). Native `preStop: { sleep: ... }` requires Kubernetes 1.30+; on older clusters use
`exec: { command: [ sleep, "5" ] }` (requires a `sleep` binary in the container image).

## Business application configuration

```yaml
# application.yaml of order-service
spring:
  application:
    name: order-service
  lifecycle:
    timeout-per-shutdown-phase: 20s
server:
  shutdown: graceful
cosid:
  namespace: ${spring.application.name}        # this service's own slots and range keys
  stores:
    remote:
      type: remote
      timeout: 2s
      options:
        baseUrl: http://cosid-server.cosid.svc:8688
  machine:
    leased:
      store: remote
      bits: 6                                  # 64 slots; see "Sizing slots and startupProbe" below
  machines:
    global:                                    # shared by every service issuing cosid80 tokens
      namespace: global-ids
      leased: { store: remote, bits: 10 }
  generators:
    order:   { strategy: segment, store: remote }
    event:   { strategy: snowflake }           # uses default machine in namespace order-service
    token:   { strategy: cosid80, machine: global }
management:
  endpoint:
    health:
      probes:
        enabled: true
      group:
        readiness:
          include: readinessState, cosid       # stop routing traffic to a pod that lost its slot
```

`/actuator/health/cosid` reports `DOWN` whenever a started machine lost its lease and has not re-acquired one (its
time-based generators fail fast with `SlotLostException`). Including `cosid` in the `readiness` group removes the
affected pod from the Service until `LeaseKeeper` acquires a new slot. **Never** add `cosid` to `liveness`: restarting
the pod will not restore an unreachable store.

### Cross-service globally unique IDs

Every service issuing `token` IDs declares the exact same `cosid.machines.global` settings (`namespace`, `bits`,
`tolerance`, `slot-offset`). The first runtime to initialize `global-ids` records that metadata in the store; any
runtime configured with different values fails startup with `NamespaceMismatchException`. Segments and the default
machine stay isolated in each service's own namespace. Low-volume or non-JVM clients can call `cosid-server`'s `/ids`
endpoint (`cosid.server.ids.enabled: true`) instead.

## Sizing slots and `startupProbe`

A leased slot remains occupied while its pod runs and, if the pod is killed without releasing it (`SIGKILL`), until its
lease expires (`ttl + tolerance`, `31s` by default). Size `bits` for **peak concurrent occupancy**:

```
slots needed ≥ max replicas (HPA maxReplicas, or spec.replicas)
             + maxSurge of a rolling update
             + pods killed within the last (ttl + tolerance)
```

Choose the next power of two with headroom. For example, a Deployment scaling up to 20 replicas with `maxSurge: 25%`
needs 25 slots during rollouts; `bits: 6` (64 slots) absorbs crash loops and evictions. For a shared namespace such as
`global-ids`, sum the peaks of **all** services sharing it. Always keep `slot-offset + 2^bits ≤ 2^layout.nodeBits` (10
node bits for `SNOWFLAKE_MS`, 20 for `COSID_80`).

### Aligning `acquire-timeout` with `startupProbe`

When all `2^bits` slots are held at startup, `LeaseKeeper.start()` retries until `acquire-timeout` (default: `ttl`,
`30s`) and then fails startup. If a pod starts multiple leased machines (such as `cosid.machine` plus
`cosid.machines.global`), they acquire sequentially, so worst-case wait is the sum of their `acquire-timeout` values.

Set the Kubernetes `startupProbe` budget (`initialDelaySeconds + periodSeconds × failureThreshold`) strictly **greater
than** normal JVM/Spring boot time plus the total `acquire-timeout` across all started leased machines; otherwise
Kubernetes kills the pod while it is legitimately waiting for an expiring slot to become free.

## Application Deployment

```yaml
apiVersion: apps/v1
kind: Deployment
metadata: { name: order-service, namespace: shop }
spec:
  replicas: 4
  strategy:
    type: RollingUpdate
    rollingUpdate: { maxSurge: 25%, maxUnavailable: 0 }
  selector: { matchLabels: { app: order-service } }
  template:
    metadata: { labels: { app: order-service } }
    spec:
      # preStop (5s) + graceful shutdown (20s) + slot releases (up to 2 attempts × 2s store timeout per machine) + margin
      terminationGracePeriodSeconds: 40
      containers:
        - name: order-service
          image: registry.example.com/shop/order-service:1.0.0
          ports: [ { name: http, containerPort: 8080 } ]
          startupProbe:
            httpGet: { path: /actuator/health/liveness, port: http }
            periodSeconds: 5
            failureThreshold: 16                # 80s: exceeds boot time + acquire-timeout (30s × 2 machines = 60s)
          livenessProbe:
            httpGet: { path: /actuator/health/liveness, port: http }
          readinessProbe:
            httpGet: { path: /actuator/health/readiness, port: http }
            periodSeconds: 5
          lifecycle:
            preStop: { sleep: { seconds: 5 } }
```

Label the `shop` namespace with `cosid-client: "true"` so the `cosid-server` `NetworkPolicy` admits traffic from it.

## Graceful shutdown (`SIGTERM` → `release`)

On `SIGTERM`, the pod executes these steps sequentially within `terminationGracePeriodSeconds`:

1. **`preStop` sleeps** while Kubernetes removes the pod IP from Service endpoints, stopping new inbound traffic.
2. **Spring graceful shutdown** drains in-flight HTTP/RPC requests (`spring.lifecycle.timeout-per-shutdown-phase`).
3. **`CosIdRuntime.close()`** closes in strict reverse dependency order:
   - Time-based generators enter their terminal state first (locking in their exact last issued timestamp), followed by
     segment and other generators.
   - Each machine releases its slot in reverse start order with the exact largest timestamp its generators issued
     (`LeaseKeeper` retries a failed release once, taking at most `2 × store.timeout` per leased machine; `StaticSlot`
     fsyncs the timestamp to `state-file`).
   - Stores close in reverse open order, and the internal virtual-thread executor terminates.

A cleanly released slot is reusable immediately, with the next holder starting strictly after the last issued timestamp.
If `terminationGracePeriodSeconds` expires early, Kubernetes sends `SIGKILL`: uniqueness is still preserved, but the
slot remains unavailable until `ttl + tolerance` elapses. Always size:

```
terminationGracePeriodSeconds > preStop + timeout-per-shutdown-phase + (2 × store.timeout × leased_machines) + margin
```

## StatefulSets: `preferred-slot` vs `machine.static` + PVC `state-file`

StatefulSet pods have stable ordinals exposed via the `apps.kubernetes.io/pod-index` label (Kubernetes 1.28+). Choose
between leased slots with `preferred-slot` (recommended) and static slots with a persistent `state-file`:

| Mode | Uniqueness Guard | Clock Regression Across Restarts | Behavior on Pod Crash / Force-Delete |
|---|---|---|---|
| `cosid.machine.leased` + `preferred-slot: ${POD_ORDINAL:}` **(Recommended)** | Store-side lease + monotonic time window | Protected by store slot `floor` | If the preferred slot is still held after a hard kill, the pod immediately leases another free slot; zero risk of duplicate IDs even on force-delete |
| `cosid.machine.static` + PVC `state-file` | **StatefulSet ordinal exclusivity alone** (no store calls) | Protected only when `state-file` resides on a per-pod PVC (`volumeClaimTemplates`) | **Danger:** force-deleting a pod on a partitioned node can run two pods with the same ordinal simultaneously, violating uniqueness; losing the PVC removes clock-regression protection |

Expose the ordinal via the Downward API:

```yaml
env:
  - name: POD_ORDINAL
    valueFrom:
      fieldRef:
        fieldPath: metadata.labels['apps.kubernetes.io/pod-index']
```

Then configure the leased preferred slot (empty fallback allows the same config to run outside a StatefulSet):

```yaml
cosid:
  machine:
    leased:
      store: remote
      bits: 6
      preferred-slot: ${POD_ORDINAL:}
```

If you still choose [static slots](../concepts/slot-lease.md#static-slots) (`cosid.machine.static`), mount a per-pod
PersistentVolumeClaim via `volumeClaimTemplates` and point `cosid.machine.static.state-file` inside that volume so the
fsynced window ceiling survives container restarts.

## Checklist

- [ ] `cosid-server`: two or more replicas, `ClusterIP` only; bearer tokens (≥ 16 chars), or `allow-anonymous` paired
  with a strict `NetworkPolicy`.
- [ ] Readiness probes: `cosid-server` uses `/actuator/health/readiness` (`cosidServerStore`); business apps include
  `cosid` in `readiness` and never in `liveness`.
- [ ] `bits` covers peak replicas + `maxSurge` + recently killed pods; all services sharing a namespace use identical
  `bits`, `tolerance`, and `slot-offset`.
- [ ] `startupProbe` budget exceeds boot time + sum of `acquire-timeout` across all started leased machines.
- [ ] `terminationGracePeriodSeconds` > `preStop` + `timeout-per-shutdown-phase` + `(2 × store.timeout × leased_machines)`
  + margin.
- [ ] StatefulSets: prefer `leased` + `preferred-slot: ${POD_ORDINAL:}`; if using `machine.static`, mount `state-file`
  on a per-pod PVC and never force-delete partitioned pods.
- [ ] Complete the remaining items in the [production checklist](production.md).
