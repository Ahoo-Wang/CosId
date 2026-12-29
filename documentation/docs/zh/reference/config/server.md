# 配置参考：cosid-server

`cosid.server.*`，由 cosid-server 的 `ServerProperties` 绑定。除此之外，服务端也读取普通的 `cosid.*`
属性（[运行时、存储、机器号](basic.md)、[生成器](generators.md)）：其后备存储是 `cosid.stores` 中的一个（且需保持
`cosid.enabled=true`）。每个属性都可以从环境变量设置，例如 `COSID_SERVER_AUTH_TOKENS_0`，存储选项也一样
（`COSID_STORES_MAIN_OPTIONS_CONNECTSTRING` 设置 `connectString`：选项键不区分大小写）。

## 属性

| 属性 | 默认值 | 校验规则与含义 |
|---|---|---|
| `cosid.server.store` | 唯一的存储 | `cosid.stores` 中的后备存储；存在多个存储时必填 |
| `cosid.server.auth.allow-anonymous` | `false` | 未配置任何 token 与客户端时，允许所有调用不带 token；**两者都没有时，服务端拒绝启动** |
| `cosid.server.auth.tokens` | `[]` | 不受限的 token（每个 ≥ 16 字符、非空、唯一、不含未解析的 `${...}`），可访问所有命名空间、key 及管理/文档路径 |
| `cosid.server.auth.clients[i].name` | `clients[i]` | 客户端名称，用于日志 |
| `cosid.server.auth.clients[i].token` | | 必填：客户端 token（≥ 16 字符、非空、在所有 token 与客户端中唯一、不含未解析的 `${...}`） |
| `cosid.server.auth.clients[i].namespaces` | `[]` | 槽位命名空间，以及首段为其中之一的区间 key；`*` 表示全部；id 端点检查 `cosid.namespace`（每个客户端须至少配置 `namespaces` 或 `key-prefixes` 之一） |
| `cosid.server.auth.clients[i].key-prefixes` | `[]` | 带有这些前缀之一的区间 key（每项须非空且不含未解析的 `${...}`） |
| `cosid.server.auth.public-paths` | `/actuator/health`、`/actuator/health/**` | 无需 token 的路径模式；列在此处的 API 端点以匿名（不受限）身份服务所有调用方，不论其发送什么 token |
| `cosid.server.limits.min-ttl` | `100ms` | 正数（`0 < min-ttl <= max-ttl`）；最短的租约 ttl |
| `cosid.server.limits.max-ttl` | `1h` | `>= min-ttl`；最长的租约 ttl |
| `cosid.server.limits.max-tolerance` | `1m` | 非负；最大的租约 tolerance |
| `cosid.server.limits.max-slot-limit` | `65536` | 正数；命名空间的最大槽位上限 |
| `cosid.server.limits.max-reserve` | `1000000000000` | 正数；一次 reserve 获取的最大区间 |
| `cosid.server.limits.max-count` | `1000` | 正数；一次 id 请求获取的最多 id 数 |
| `cosid.server.limits.max-keys-per-namespace` | `10000` | 非负；单个服务端实例上，一个 client 在一个命名空间中使用的区间 key 数（`0` 表示不设上限；超限返回 `429`） |
| `cosid.server.limits.max-namespaces-per-client` | `1000` | 非负；单个服务端实例上，一个 client 使用区间 key 的命名空间数（`0` 表示不设上限；超限返回 `429`） |
| `cosid.server.limits.key-idle-timeout` | `1h` | 非负；超过这么久未使用的区间 key 不再计数（`0` 表示一直计数） |
| `cosid.server.blocking.threads` | `64` | 正数；执行存储调用的有界线程池 |
| `cosid.server.blocking.queue-capacity` | `1024` | 非负；可以排队等待的调用数；超出时返回 `503` 与 `Retry-After: 1` |
| `cosid.server.ids.enabled` | `false` | 可选的 `/ids/**` 端点；开启后拒绝名为 `strings` 或 `periodic` 的生成器 |
| `cosid.server.docs.public` | `false` | OpenAPI 文档与 Swagger UI 无需 token（追加到 `auth.public-paths`）；"Try it out" 发出的调用仍然需要 |

## 安全、限流与镜像默认值

- **鉴权范围**：client token 只能访问存储原语与 `/ids/**`（位于 `spring.mvc.servlet.path` 之下）；其他路径，包括 Actuator 与
  springdoc，都需要 `tokens` 中的 token（否则返回 `403`；缺少或无效 token 返回 `401`）。`management.server.port` 不同于
  `server.port` 时服务端拒绝启动，匿名模式除外。包含 `.` 或 `..` 路径段的请求返回 `400`，所有响应均带 `Cache-Control: no-store`。
- **超限响应**：超出 `limits.*` 返回 HTTP `400`，但 `max-keys-per-namespace` 与 `max-namespaces-per-client` 返回 `429`。
  `blocking.*` 饱和时返回 `503` 并附带 `Retry-After: 1`。
- **JDBC 后备存储连接池**：当后备存储是通过 `options.url` 配置的 `jdbc` 时，服务端会创建容量为
  `blocking.threads + generators + 1` 的 HikariCP 连接池（最小空闲 `min(2, poolSize)`，连接超时 `max(250ms, store.timeout)`），
  由服务端接口与自身 `CosIdRuntime` 共享。
- **镜像默认值（`application.yaml`）**：`server.port: 8688`，请求运行在虚拟线程上（`spring.threads.virtual.enabled: true`；
  设置 `SPRING_THREADS_VIRTUAL_ENABLED=false` 即可关闭），开启健康探针且 readiness 组包含后备存储（健康贡献者 `cosidServerStore`），
  `springdoc.show-actuator: true`，Actuator 暴露 `health`、`info`、`prometheus` 与 `cosid`，`cosid.namespace` 默认为
  `${spring.application.name}`（`cosid-server`）。

## 从 4.x proxy server 迁移

`cosid-migration config` 会把所有 `cosid.proxy.server.*` 键报为丢弃；它们在 5.0 最接近的设置：

| 4.x `cosid.proxy.server.*` | cosid-server |
|---|---|
| `namespaces`（整台服务只服务这些命名空间） | 没有整台服务的列表：把每个 token 都写成带 `namespaces` 的 client（`auth.clients[i]`）；`auth.tokens` 中的 token 可访问所有命名空间 |
| `auth.*` | `auth.tokens`、`auth.clients[i]`、`auth.public-paths`、`auth.allow-anonymous` |
| `segment.max-step` | `limits.max-reserve` |
| `segment.max-distributors` | `limits.max-keys-per-namespace`（按 client 与命名空间） |
| `min-safe-guard-duration` | `limits.min-ttl`：租约是时间窗口，没有 guard |
| `max-clock-skew` | `limits.max-tolerance`：时钟偏差只在租约 tolerance 内影响可用性，从不影响唯一性（D22） |
| `blocking.*` | `blocking.threads`、`blocking.queue-capacity` |
