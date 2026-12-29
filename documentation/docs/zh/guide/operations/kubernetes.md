# Kubernetes

本运维手册介绍如何在 Kubernetes 上部署 CosId 5：ID 在哪里生成、谁持有槽位与号段、如何规划槽位容量、探针如何与 `acquire-timeout` 对齐、StatefulSet 如何处理槽位身份，以及 pod 如何优雅停机做到既不丢号也不重号。

## 推荐架构

```
┌──────── 命名空间 shop ──────────┐      ┌──────── 命名空间 cosid ─────────┐
│ order-service pods              │      │ cosid-server pods（2 个以上）   │
│   CosIdRuntime（进程内）        │      │   无状态，ClusterIP Service     │
│   segment / snowflake / cosid80 │─────▶│   /ranges:*  /slots:*           │──▶ MySQL / Redis /
│   store: remote                 │ HTTP │                                 │    MongoDB / ZooKeeper
│ payment-service pods  ...       │─────▶│                                 │
└─────────────────────────────────┘      └─────────────────────────────────┘
```

- **ID 在业务 pod 进程内生成**，由每个 pod 自身的 `CosIdRuntime` 负责。发号零网络开销：号段生成器从本地已预留区间取值，时间型生成器在已租用的槽位时间窗口内发号。
- **`cosid-server` 是无状态的租约与号段权威。** 业务 pod 通过 `remote` 存储连接它，`cosid-server` 将每次原语调用转发给后端存储。它作为无状态 Deployment 部署两个及以上副本即可。只有 `cosid-server` 持有数据库凭据，业务 pod 无需任何存储凭据。
- **每个 Deployment 动态租用槽位**（`cosid.machine.leased`）：pod 启动时获取空闲槽位，关闭时释放，无需固定 pod 身份。
- **跨服务全局唯一的 ID** 使用共享命名空间中的[命名 machine](../concepts/slot-lease.md#命名-machine)（`cosid.machines.<name>.namespace`）；其余生成器仍保持在各自服务的命名空间内。

业务 pod 也可以直接连接存储（`type: jdbc`、`redis`、`mongo`、`zookeeper`）而跳过 `cosid-server`。当多个服务共用同一存储、不希望向每个工作负载分发数据库凭据，或存在非 JVM 客户端需要调用 `/ids` 时，部署 `cosid-server` 最具收益。

## 部署 `cosid-server`

以下示例使用 MySQL 作为 `cosid-server` 的后端存储并启用**免 token 模式**，这仅在受信任的集群内网中安全（见[受信任的内网免 token 部署](../server.md#受信任的内网免-token-部署)）：仅使用绝不对外暴露的 `ClusterIP` Service，并配合 `NetworkPolicy` 仅放行带标签的业务命名空间。若改用 Bearer Token 认证，请移除 `COSID_SERVER_AUTH_ALLOW_ANONYMOUS`，并通过 Secret 注入 `COSID_SERVER_AUTH_TOKENS_0`（至少 16 个字符）。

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
          # liveness 不访问存储；readiness 通过 cosidServerStore 探测存储（2s 超时，结果复用 1s）。
          livenessProbe:
            httpGet: { path: /actuator/health/liveness, port: http }
            periodSeconds: 10
          readinessProbe:
            httpGet: { path: /actuator/health/readiness, port: http }
            periodSeconds: 5
            failureThreshold: 2
          lifecycle:
            preStop: { sleep: { seconds: 5 } }   # 先让 Service 摘除端点，再停止接收请求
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
# 仅放行带有标签 cosid-client=true 的业务命名空间。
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

请事先使用[表结构文件](../backends/jdbc.md#表结构)建表（`initSchema` 仅用于开发环境）。原生 `preStop: { sleep: ... }` 需要 Kubernetes 1.30 及以上版本；更早的集群请使用 `exec: { command: [ sleep, "5" ] }`（容器镜像中需包含 `sleep` 命令）。

## 业务应用配置

```yaml
# order-service 的 application.yaml
spring:
  application:
    name: order-service
  lifecycle:
    timeout-per-shutdown-phase: 20s
server:
  shutdown: graceful
cosid:
  namespace: ${spring.application.name}        # 本服务自己的槽位与 range key
  stores:
    remote:
      type: remote
      timeout: 2s
      options:
        baseUrl: http://cosid-server.cosid.svc:8688
  machine:
    leased:
      store: remote
      bits: 6                                  # 64 个槽位，见下文"规划槽位与 startupProbe"
  machines:
    global:                                    # 所有签发 cosid80 token 的服务共用
      namespace: global-ids
      leased: { store: remote, bits: 10 }
  generators:
    order:   { strategy: segment, store: remote }
    event:   { strategy: snowflake }           # 使用默认 machine，命名空间 order-service
    token:   { strategy: cosid80, machine: global }
management:
  endpoint:
    health:
      probes:
        enabled: true
      group:
        readiness:
          include: readinessState, cosid       # 丢失槽位的 pod 立即停止接收流量
```

当任意已启动的 machine 丢失租约且尚未重新获取时，`/actuator/health/cosid` 返回 `DOWN`（其上的时间型生成器以 `SlotLostException` 快速失败）。将 `cosid` 加入 `readiness` 健康检查组可把异常 pod 移出 Service，直到 `LeaseKeeper` 重新取得槽位。**绝不要**把 `cosid` 加入 `liveness`：重启 pod 无法让不可达的存储恢复。

### 跨服务全局唯一 ID

每个签发 `token` 的服务必须声明完全一致的 `cosid.machines.global` 参数（`namespace`、`bits`、`tolerance`、`slot-offset`）。第一个初始化 `global-ids` 的运行时会在存储中写入这些元数据，参数不同的运行时在启动时会因 `NamespaceMismatchException` 失败。号段与默认 machine 保持在各服务自己的命名空间内互不干扰。低频调用或非 JVM 客户端可以改为调用 `cosid-server` 的 `/ids` 端点（`cosid.server.ids.enabled: true`）。

## 规划槽位与 `startupProbe`

租用的槽位在 pod 运行期间一直被占用；如果 pod 未及释放即被强制杀死（`SIGKILL`），该槽位会一直占用到租约过期（`ttl + tolerance`，默认 `31s`）。请按**峰值并发占用**计算 `bits`：

```
所需槽位 ≥ 最大副本数（HPA 的 maxReplicas，或 spec.replicas）
         + 滚动更新的 maxSurge
         + 最近 (ttl + tolerance) 内被强制杀死的 pod 数
```

取留有余量的下一个 2 的幂。例如，最多扩展到 20 个副本、`maxSurge: 25%` 的 Deployment 在滚动更新时需要 25 个槽位；选择 `bits: 6`（64 个槽位）可从容吸收崩溃重启与驱逐。对于 `global-ids` 这样的共享命名空间，需累加**所有**共享服务的峰值。始终满足 `slot-offset + 2^bits ≤ 2^layout.nodeBits`（`SNOWFLAKE_MS` 为 10 位节点，`COSID_80` 为 20 位节点）。

### 将 `acquire-timeout` 与 `startupProbe` 对齐

当启动时所有 `2^bits` 个槽位均被占用，`LeaseKeeper.start()` 会持续重试直至 `acquire-timeout`（默认等于 `ttl`，即 `30s`），超时后启动失败。若一个 pod 启动了多个租用 machine（如 `cosid.machine` 加上 `cosid.machines.global`），它们按顺序依次获取槽位，最坏情况下的阻塞时间为所有 machine 的 `acquire-timeout` 之和。

因此 Kubernetes 的 `startupProbe` 预算（`initialDelaySeconds + periodSeconds × failureThreshold`）必须严格**大于**正常 JVM/Spring 启动耗时加上所有已启动租用 machine 的 `acquire-timeout` 总和，否则 Kubernetes 会在 pod 合法等待过期槽位释放的过程中提前将其杀死。

## 业务应用 Deployment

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
      # preStop（5s）+ 优雅停机（20s）+ 槽位释放（每个 machine 最多 2 次尝试 × 2s 存储超时）+ 余量
      terminationGracePeriodSeconds: 40
      containers:
        - name: order-service
          image: registry.example.com/shop/order-service:1.0.0
          ports: [ { name: http, containerPort: 8080 } ]
          startupProbe:
            httpGet: { path: /actuator/health/liveness, port: http }
            periodSeconds: 5
            failureThreshold: 16                # 80s：长于启动耗时 + acquire-timeout（2 个 machine × 30s = 60s）
          livenessProbe:
            httpGet: { path: /actuator/health/liveness, port: http }
          readinessProbe:
            httpGet: { path: /actuator/health/readiness, port: http }
            periodSeconds: 5
          lifecycle:
            preStop: { sleep: { seconds: 5 } }
```

为 `shop` 命名空间打上标签 `cosid-client: "true"`，上面的 `cosid-server` `NetworkPolicy` 才会放行来自该命名空间的流量。

## 优雅停机（`SIGTERM` → `release`）

收到 `SIGTERM` 后，pod 必须在 `terminationGracePeriodSeconds` 内依次完成以下步骤：

1. **`preStop` 休眠**：等待 Kubernetes 将该 pod IP 从 Service 端点摘除，停止新的入站流量。
2. **Spring 优雅停机**：排空正在处理的 HTTP/RPC 请求（`spring.lifecycle.timeout-per-shutdown-phase`）。
3. **`CosIdRuntime.close()`** 按严格的反向依赖顺序关闭：
   - 时间型生成器首先进入终态（锁定精确的最后发号时间戳），随后关闭号段与其他生成器。
   - 每个 machine 按启动逆序以各自生成器发出的精确最大时间戳释放槽位（`LeaseKeeper` 在释放出错时会重试一次，每个租用 machine 最多耗时 `2 × store.timeout`；`StaticSlot` 则将该时间戳 fsync 到 `state-file`）。
   - 按打开逆序关闭存储，并停止内部虚拟线程执行器。

优雅释放的槽位可立即复用，下一个持有者严格紧接最后发号时间戳之后继续发号。如果 `terminationGracePeriodSeconds` 提前耗尽，Kubernetes 会发送 `SIGKILL`：唯一性仍然安全，但槽位会一直不可用直至 `ttl + tolerance` 过期。始终保证：

```
terminationGracePeriodSeconds > preStop + timeout-per-shutdown-phase + (2 × store.timeout × 租用 machine 数) + 余量
```

## StatefulSet：`preferred-slot` 与 `machine.static` + PVC `state-file` 对比

StatefulSet 的 pod 拥有稳定的序号，Kubernetes 1.28+ 会通过标签 `apps.kubernetes.io/pod-index` 暴露该序号。请在租用槽位配 `preferred-slot`（推荐）与静态槽位配持久化 `state-file` 之间权衡：

| 模式 | 唯一性保障 | 跨重启时钟回拨防护 | Pod 崩溃 / 强制删除行为 |
|---|---|---|---|
| `cosid.machine.leased` + `preferred-slot: ${POD_ORDINAL:}` **（推荐）** | 存储端租约 + 单调时间窗口 | 由存储端槽位 `floor` 防护 | 强制杀死后若首选槽位仍被占用，pod 立即改租其他空闲槽位；即使强制删除 pod 也不会重号 |
| `cosid.machine.static` + PVC `state-file` | **完全依赖 StatefulSet 序号互斥**（无存储调用） | 仅当 `state-file` 位于每 pod 独立 PVC（`volumeClaimTemplates`）时有效 | **高风险**：在节点失联时强制删除 pod 可能导致两个同序号 pod 同时运行而破坏唯一性；PVC 丢失会失去时钟回拨防护 |

通过 Downward API 注入 pod 序号：

```yaml
env:
  - name: POD_ORDINAL
    valueFrom:
      fieldRef:
        fieldPath: metadata.labels['apps.kubernetes.io/pod-index']
```

随后配置租用模式的首选槽位（空默认值允许同一份配置在非 StatefulSet 环境下运行）：

```yaml
cosid:
  machine:
    leased:
      store: remote
      bits: 6
      preferred-slot: ${POD_ORDINAL:}
```

如果仍选择[静态槽位](../concepts/slot-lease.md#静态槽位)（`cosid.machine.static`），必须通过 `volumeClaimTemplates` 为每个 pod 挂载独立 PersistentVolumeClaim，并将 `cosid.machine.static.state-file` 指向该卷内路径，确保 fsync 的时间窗口 ceiling 在容器重启后不丢失。

## 检查清单

- [ ] `cosid-server`：两个及以上副本，仅使用 `ClusterIP`；配置 Bearer Token（≥ 16 字符），或在严格 `NetworkPolicy` 保护下启用 `allow-anonymous`。
- [ ] Readiness 探针：`cosid-server` 使用 `/actuator/health/readiness`（`cosidServerStore`）；业务应用将 `cosid` 加入 `readiness`，绝不加入 `liveness`。
- [ ] `bits` 覆盖峰值副本 + `maxSurge` + 近期被强制杀死的 pod；共享命名空间的所有服务使用相同的 `bits`、`tolerance` 与 `slot-offset`。
- [ ] `startupProbe` 预算大于应用启动时间 + 所有已启动租用 machine 的 `acquire-timeout` 总和。
- [ ] `terminationGracePeriodSeconds` > `preStop` + `timeout-per-shutdown-phase` + `(2 × store.timeout × 租用 machine 数)` + 余量。
- [ ] StatefulSet：优先使用 `leased` + `preferred-slot: ${POD_ORDINAL:}`；若使用 `machine.static`，必须将 `state-file` 挂载在每 pod 独立 PVC 上，且切勿强制删除处于网络分区节点上的 pod。
- [ ] 完成[生产检查清单](production.md)中的其余条目。
