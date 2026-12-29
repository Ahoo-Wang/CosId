# Configuration Reference: cosid-server

`cosid.server.*`, bound by `ServerProperties` of cosid-server. Besides these, the server reads the ordinary `cosid.*`
properties ([runtime, stores, machine](basic.md), [generators](generators.md)): its backing store is one of
`cosid.stores` (and `cosid.enabled` must stay `true`). Every property can be set from the environment, as in
`COSID_SERVER_AUTH_TOKENS_0`, store options included (`COSID_STORES_MAIN_OPTIONS_CONNECTSTRING` sets `connectString`:
their case does not count).

## Properties

| Property | Default | Validation / Meaning |
|---|---|---|
| `cosid.server.store` | the only store | the backing store among `cosid.stores`; required when there are several |
| `cosid.server.auth.allow-anonymous` | `false` | allow every call without a token when no token and no client is configured; **without either, the server refuses to start** |
| `cosid.server.auth.tokens` | `[]` | unrestricted tokens (each ≥ 16 chars, non-blank, unique, no unresolved `${...}`) that may use every namespace, key, and management/docs path |
| `cosid.server.auth.clients[i].name` | `clients[i]` | the client name, for logs |
| `cosid.server.auth.clients[i].token` | | required: token (≥ 16 chars, non-blank, unique across all tokens and clients, no unresolved `${...}`) |
| `cosid.server.auth.clients[i].namespaces` | `[]` | slot namespaces, and range keys whose first segment is one of them; `*` for all; the id endpoints check `cosid.namespace` (each client needs at least one of `namespaces` or `key-prefixes`) |
| `cosid.server.auth.clients[i].key-prefixes` | `[]` | range keys with one of these prefixes (entries must be non-blank and free of unresolved `${...}`) |
| `cosid.server.auth.public-paths` | `/actuator/health`, `/actuator/health/**` | path patterns that need no token; an endpoint of the API listed here serves every caller as anonymous (unrestricted), whatever token it sends |
| `cosid.server.limits.min-ttl` | `100ms` | positive (`0 < min-ttl <= max-ttl`); the shortest lease ttl |
| `cosid.server.limits.max-ttl` | `1h` | `>= min-ttl`; the longest lease ttl |
| `cosid.server.limits.max-tolerance` | `1m` | non-negative; the largest lease tolerance |
| `cosid.server.limits.max-slot-limit` | `65536` | positive; the largest slot limit of a namespace |
| `cosid.server.limits.max-reserve` | `1000000000000` | positive; the largest range one reserve takes |
| `cosid.server.limits.max-count` | `1000` | positive; the most ids one id request takes |
| `cosid.server.limits.max-keys-per-namespace` | `10000` | non-negative; range keys one client may use in one namespace on one server instance (`0` for no cap; exceeding returns `429`) |
| `cosid.server.limits.max-namespaces-per-client` | `1000` | non-negative; namespaces one client may use range keys in on one server instance (`0` for no cap; exceeding returns `429`) |
| `cosid.server.limits.key-idle-timeout` | `1h` | non-negative; a range key unused this long no longer counts (`0` keeps every key) |
| `cosid.server.blocking.threads` | `64` | positive; the bounded pool the store calls run on |
| `cosid.server.blocking.queue-capacity` | `1024` | non-negative; calls that may wait; beyond it `503` with `Retry-After: 1` |
| `cosid.server.ids.enabled` | `false` | the optional `/ids/**` endpoints; generators named `strings` or `periodic` are then refused |
| `cosid.server.docs.public` | `false` | the OpenAPI document and Swagger UI need no token (added to `auth.public-paths`); their "Try it out" calls still do |

## Security, limits, and image defaults

- **Authentication scope**: A client token may use only the store primitives and `/ids/**` (under
  `spring.mvc.servlet.path`); every other path, Actuator and springdoc included, needs a token of `tokens` (`403`
  otherwise; missing or invalid token returns `401`). The server refuses a `management.server.port` other than
  `server.port` unless it is anonymous. Requests containing `.` or `..` path segments are rejected with `400`, and every
  response carries `Cache-Control: no-store`.
- **Limit violations**: Exceeding `limits.*` returns HTTP `400`, except `max-keys-per-namespace` and
  `max-namespaces-per-client` which return `429`. Saturating `blocking.*` returns `503` with `Retry-After: 1`.
- **JDBC backing store pool**: When the backing store is `jdbc` configured via `options.url`, the server opens a
  HikariCP pool sized to `blocking.threads + generators + 1` (minimum idle `min(2, poolSize)`, connection timeout
  `max(250ms, store.timeout)`), shared by both the server endpoints and its own `CosIdRuntime`.
- **Image defaults (`application.yaml`)**: `server.port: 8688`, requests on virtual threads
  (`spring.threads.virtual.enabled: true`; `SPRING_THREADS_VIRTUAL_ENABLED=false` turns it off), health probes enabled
  with the backing store in the readiness group (contributor `cosidServerStore`), `springdoc.show-actuator: true`,
  Actuator exposing `health`, `info`, `prometheus`, and `cosid`, and `cosid.namespace` defaulting to
  `${spring.application.name}` (`cosid-server`).

## From the 4.x proxy server

`cosid-migration config` reports every `cosid.proxy.server.*` key as dropped; their closest 5.0 settings:

| 4.x `cosid.proxy.server.*` | cosid-server |
|---|---|
| `namespaces` (the server serves these namespaces only) | no server-wide list: give every token as a client with its `namespaces` (`auth.clients[i]`); a token of `auth.tokens` reaches every namespace |
| `auth.*` | `auth.tokens`, `auth.clients[i]`, `auth.public-paths`, `auth.allow-anonymous` |
| `segment.max-step` | `limits.max-reserve` |
| `segment.max-distributors` | `limits.max-keys-per-namespace` (per client and namespace) |
| `min-safe-guard-duration` | `limits.min-ttl`: a lease is a time window, no guard |
| `max-clock-skew` | `limits.max-tolerance`: skew costs availability within the lease tolerance, never uniqueness (D22) |
| `blocking.*` | `blocking.threads`, `blocking.queue-capacity` |
