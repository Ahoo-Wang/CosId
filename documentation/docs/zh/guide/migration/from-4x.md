# 从 4.x 迁移到 5.0

CosId 5.0 不保留任何向后兼容代码（D1）：Java API、配置与存储格式均与 4.x 不兼容。唯一的桥梁是离线工具 **`cosid-migration`**。它读取 4.x 存储数据，写入 5.0 存储数据以确保新 ID 绝不与 4.x 已发出的 ID 冲突，并转换 `cosid.*` 配置。

::: danger 不允许新旧混跑
4.x 与 5.0 **绝不在同一命名空间中运行**，哪怕一瞬间也不行。迁移前必须停止该命名空间下的所有 4.x 实例，仅在验证通过后启动 5.0。这是一次离线切换，而非滚动升级。
:::

简单的部署也可以不用工具，在停机窗口内手工迁移：见[不用工具的停机迁移](#不用工具的停机迁移)。

## 工具的保证

| # | 约束 | 机制 |
|---|---|---|
| M1 | 号段：5.0 的第一个区间位于 4.x 预留过的一切之后 | 按 key，`next = lastMaxId + 1 + gap` |
| M2 | 时间型 ID：5.0 的第一个时间戳晚于所有 4.x 时间戳 | 命名空间的每个槽位都设置 `next_floor = W` |
| M3 | 5.0 与 4.x 的时间型 ID 绝不在同一列中重叠 | 保留 4.x 的布局与 epoch（D16）；`plan` 与 `apply` 会校验自定义布局 |

`W = max(T_apply, T4 + 1s) + sourceSkew`，其中 `T_apply` 是 `apply` 写入时源存储与目标存储之间的最新时钟，`T4` 是 4.x 机器号记录中的最大时间戳，`sourceSkew`（默认 `10s`）是 4.x 允许的时钟偏差。迁移后，第一个时间型 ID 会等待时钟越过 `W`（最多约 `sourceSkew`）。

## 获取工具

`cosid-migration.jar` 是随各版本发布的可执行 fat jar（Java 21），也可在本地通过 `./gradlew :migration:shadowJar` 构建（`migration/build/libs/cosid-migration.jar`）。

```bash
java -jar cosid-migration.jar --help
```

源与目标可以使用不同的存储类型（Redis → JDBC、MongoDB → ZooKeeper 等）：

| 位置 | 读取的 4.x 数据 | 写入的 5.0 数据 |
|---|---|---|
| `jdbc:<url>`，选项 `user`/`username`、`password` | `cosid(name, last_max_id)`、`cosid_machine`（`segmentTable`、`machineTable`） | `cosid_range`、`cosid_slot`、`cosid_namespace`（`rangeTable`、`slotTable`、`namespaceTable`、`initSchema=true`、`dialect`） |
| `redis://` / `rediss://`，选项 `user`/`username`、`password`、`cluster=true` | `cosid:{ns.name}.adder`、`cosid:{ns}:*` 机器号 key | `cosid:{key}`、`cosid:{key}:sealed`、`cosid:{ns}:meta`、`:slot`、`:free`、`:live` |
| `mongodb://` / `mongodb+srv://`，选项 `user`/`username`、`password`、`database`（`cosid_db`）、`authSource` | `cosid`、`cosid_machine` | `cosid_range`、`cosid_namespace`、`cosid_slot` |
| `zookeeper://host:port[,host:port][/chroot]` | `/cosid/{ns}.{name}`、`/cosid/{ns}/…` | `/cosid/range/{key}`、`/cosid/slot/{ns}/…` |

每条命令均通过 `--from-option password=…` / `--to-option password=…`（以及 `--machine-from-option` / `--machine-to-option`），或环境变量 `COSID_MIGRATION_FROM_PASSWORD`、`COSID_MIGRATION_TO_PASSWORD`、`COSID_MIGRATION_MACHINE_FROM_PASSWORD`、`COSID_MIGRATION_MACHINE_TO_PASSWORD` 提供密码。密码绝不会写入 `plan.json`。

## 操作手册

### 1. 停止所有 4.x 实例

停止该命名空间下的**每一个** 4.x 实例——包括只用号段的服务，以及不会留下机器号记录的 Manual 或 StatefulSet 实例。由于任何存储都无法证明所有客户端均已停止，工具提供三重防护：显式确认（`--confirm-stopped`）、静默期观察（`--observe`）与源数据封存（第 3 步）。

### 2. 规划（只读）

```bash
java -jar cosid-migration.jar plan \
  --from redis://redis-4x:6379 \
  --to jdbc:mysql://db/cosid --to-option user=cosid \
  --namespace shop \
  --layout-config application.yaml     # 4.x 配置：布局、分组模式、share
```

通读完整报告：映射后的 key 与目标值、`NOT MIGRATED` 的 key 及原因、`W` 估计值、布局检查与警告。逐项修正后重新运行 `plan`：

- **`--profile <name>`**（可重复；生产不指定 profile 时写 `--profile default`）：当文件包含设置了 `cosid.*` 键的条件文档（YAML 中 `---` 或 `.properties` 中 `#---` / `!---` 之后带 `spring.config.activate.on-profile` 或旧版 `spring.profiles`）时必须指定。匹配的文档按 Spring Boot 规则依文件顺序合并，报告会列出已合并与已排除的文档。不提供时将拒绝执行，防止其他 profile 的机器号、epoch 或命名空间混入。`apply` 与 `config` 需传入相同的 `--profile`。
  - **绝不要把不同部署的 profile 写在一起**（例如 `eu` 与 `us`）：后面的文档会覆盖前面，所有部署都会拿到它的配置。请为每个部署各自执行一次 `config`，指定各自的 `--profile` 与 `--output`。只要命名空间、存储与分组 pattern 相同，`plan` 与 `apply` 只需执行一次（布局可以不同，`config` 会给出警告）。
  - **占位符与 `on-cloud-platform`**：当 `on-profile` 或 `spring.profiles.*` 中含 `${..}` 或 Maven `@..@` 占位符，或存在影响 `cosid.*` 键的 `spring.config.activate.on-cloud-platform` 条件时，工具会拒绝。请显式传入 `--profile` 或传入解析后的文件副本（`@..@` 可取构建出的 jar 中的文件）。
  - **YAML 别名、合并键与跨文档宽松拼写重复**：工具拒绝含 YAML 别名（`*name`）与合并键（`<<`）的文件，因为解析树不会像 Spring Boot 那样展开它们——请传入不含锚点、别名或合并键的展开副本。跨多个合并文档时，若同一映射项（`cosid.segment.provider`、`cosid.snowflake.provider`、`cosid.generators`、`cosid.stores` 下）使用了不同的宽松拼写（例如一个文档写 `trade-id`，另一个写 `tradeId`），工具同样拒绝——请统一所有文档中的拼写。
  - 只读取指定的文件，不会自动读取旁边的 `application-<profile>.yaml` 或处理 `spring.config.import`。
- **`--rename old=new`**：重命名在 5.0 中不合法（含 `/`）或需要改名的 4.x 号段。4.x 的 share `__share__` 映射为 `default`（同时启用 4.x snowflake share 时为 `segment-share`）。
- **`--group-pattern name=yyyy-MM-dd`**：当 `--layout-config` 未给出 pattern，且分组号段的分组键不是 2013–2099 年的 5.0 预设（`yyyy`、`yyyyMM`、`yyyyMMdd`）时指定其 4.x 分组格式（`2612` 是 `yyMM` 的 2026 年 12 月，无 pattern 时列为 `NOT MIGRATED`）。其 key 会重排为同粒度预设。**每个周期都会迁移，包括过去的周期**，因为 4.x 使用服务器默认时区。
- **`--group-locale fr-FR`**：当分组格式包含文本（如 `MMM`，法语为 `2026-nov.`）时指定 4.x JVM 的默认格式区域设置；默认为 `Locale.ROOT`，并写入 `plan.json` 供 `apply` 使用。
- **`--slot-bits`**（默认取 4.x `machine-bit`，10）与 **`--tolerance`**（`1s`）：5.0 命名空间的槽位参数。
- **`--machine-from <4.x 存储>` 与 `--machine-to <5.0 存储>`**：当 4.x 将机器号与号段分开放置在不同存储时（`cosid.machine.distributor.type` ≠ `cosid.segment.distributor.type`）必须同时指定；`plan` 会与 `--layout-config` 核对并拒绝未声明的拆分。
- **`--target-config application-5.yaml`**：改用手写的 5.0 配置而非转换后的 4.x 布局进行 M3 布局校验。
- **存储选项**：按 5.0 存储规则校验（忽略大小写、`-` 与 `_`，例如 `range-table` 等同 `rangeTable`）；未知或拼错的键会被直接拒绝，防止数据误写入默认表。

全部选项与 JSON 结构见 [migration/README.md](https://github.com/Ahoo-Wang/CosId/blob/main/migration/README.md#commands)。

key 映射规则：`{ns}.{name}` → `{ns}/{name}`；分组 `{ns}.{name}@{groupKey}` → `{ns}/{name}/{period}`。

### 3. 应用

```bash
java -jar cosid-migration.jar apply --plan plan.json --confirm-stopped --layout-config application.yaml
```

1. **静默期（`--observe`，默认 `2m`）**：对所有 4.x 号段与机器号记录做快照，等待 `--observe` 后再次读取，**任何变化都会中止**（说明仍有 4.x 实例在运行）。
2. **封存源数据**（默认开启；`--no-seal-source` 关闭）：对每个 4.x 号段原子增加 `--seal-gap`（`2^40` = `1099511627776`；多次运行需保持一致），并计算 `lastMaxId = sealed − sealGap`。每完成一个封存就会原子写入同级 `<result>.seals.json` 检查点（绑定 `planSha256` 与 `namespace`），重跑时仅跳过已封存的 key。遗漏的 4.x 实例只会拿到远高于 5.0 的区间，且 `verify` 会将其报出。
3. **写入目标**：将每个 5.0 range key 提升至 `next = lastMaxId + 1 + gap`，写入命名空间元数据 `{limit, tolerance, slotOffset}`，并将所有槽位初始化为 `next_floor = W`。目标值只升不降（`max(current, planned)`）。

**Redis 副本同步写入**：当写入的主节点存在已连接副本时，每次写入（封存、提升、准备槽位）都会在该 key 所属主节点的连接上执行，并紧接 `WAIT 1`（5s 超时）。若 5s 内无副本确认，或写入与 `WAIT` 期间连接断开，`apply` 会中止，因为此时发生 failover 可能丢失写入。修复 Redis 复制后重跑 `apply` 即可；封存失败的号段会重新封存，若前一次写入已落盘，该号段的首个 5.0 ID 会再上移一个封存间隔。

其他 `apply` 选项：

- `--allow-unmigrated <ns>.<name>`：显式放行指定的 `NOT MIGRATED` key（否则 `apply` 中止）。须确保没有任何 5.0 生成器向其 ID 空间发号。
- `--gap <n>`（`0`）：在 `lastMaxId + 1` 之外为所有迁移的号段额外增加的余量。
- `--confirm-exclusive <4.x 命名空间>`：当 4.x 号段使用不同于 `cosid.namespace` 的 `namespace` 时必须提供（请先阅读[多个服务共用的号段计数器](#多个服务共用的号段计数器)）。
- `--layout-config`、`--target-config`、`--profile`、`--from-option`、`--to-option`、`--machine-from-option`、`--machine-to-option`：再次传入配置、profile 与存储密码。

`apply` 是幂等的，崩溃或超时后可直接重跑。若 5.0 命名空间已存在存活槽位租约或槽位参数不匹配，会拒绝执行。输出文件 `apply-result.json` 记录了 `T_apply`、`W` 与 ISO-8601 格式的 `notBefore`。

### 4. 验证

```bash
java -jar cosid-migration.jar verify --plan plan.json --result apply-result.json
```

重新读取两端存储，检查 M1–M3、确认封存后无任何 4.x 号段或机器号记录增长，并检查是否存在 `--allow-unmigrated` 之外的未迁移 4.x key。退出码 `1` 表示存在问题。5.0 启动后该命令依然有效。若出现关于独立命名空间号段的 `WARNING`，说明结果文件来自 5.1.2 之前的工具且缺少 `confirmedExclusive`——[请核查其他服务](#多个服务共用的号段计数器)。

### 5. 转换配置

```bash
java -jar cosid-migration.jar config --input application.yaml --result apply-result.json \
  --output application-5.yaml --zone Asia/Shanghai
```

将 4.x `cosid.*` 配置转换为 5.0 模型。**启动 5.0 前请逐条审阅输出文件顶部的注释。** 每个号段生成器都必须在 `apply-result.json` 中接上对应的 key（周期号段需匹配其 4、6 或 8 位周期长度），否则失败；4.x 从未发过号的生成器需用 `--allow-new <generator>` 放行。含 profile 文档时需传入 `--profile`。静态槽位会写入 `not-before: W`。4.x proxy 配置转换为 `remote` 存储（`baseUrl`、`token`、`connectTimeout`、`requestTimeout`）。

**`--zone` 指定 4.x 服务器所运行的时区。** 它用于 4.x 配置未写明时区的项（分组号段以及未配置 `zone-id` 的 friendly 文本）。不指定时，`config` 采用本机时区并在报告中注明。对 friendly 模式的 `CosIdGenerator`，若时区落后于 4.x 服务器（例如服务器在 `Asia/Shanghai` 却写成 UTC），5.0 会写出 4.x 已写过的本地时间——而文本就是完整的 ID。

关键转换规则：

- **存储以 `apply` 为准**：`cosid.stores` 采用 `apply-result.json` 中的 `target` 与 `machineTarget`（带入 JDBC 表名、Mongo `database`、Redis `cluster` 与 ZooKeeper `connectString`，绝不写密码）。跨类型迁移（如 Redis → JDBC）后需引入目标存储模块与客户端（JDBC 为 `DataSource`）。每个已迁移的普通号段还会把迁移后的 `next` 写入 `initial-offset` 作为纵深防护。
- **4.x 存储选项与超时**：`redis.wait-replicas: N` → `wait: N`、`jdbc.fetch-plan` → `fetchPlan`、`mongo.write-concern` → `writeConcern`、`cosid.zookeeper.retry.*` → `retry.{baseSleepTime,maxRetries,maxSleep}`。若存储 `timeout` 大于默认 `3s` 的 `reserve-timeout`，`config` 会自动调高对应生成器的 `reserve-timeout`。含点号的映射名在输出 YAML 中自动加方括号（`"[orders.Order]"`）。
- **Friendly 文本补零**：4.x 的 `snowflake_friendly` 与 `@AsString(FRIENDLY_ID)` 默认不对节点号与序列补零（`…-1-5`），而 5.0 默认补零（`…-0001-0005`）。`config` 会写出 `pad-start: false` 以保持原格式；代码中给 `@AsString` 设置 `padStart = false`。两种格式均可解码。
- **会回拨时钟的时区（夏令时）中的 friendly 文本**：friendly 文本不含时区偏移，在重复的一小时内两个 ID 可能生成相同文本。由于 `cosid80` 只有文本形式，5.0 拒绝此类时区：`config` 会将其改写为该时区今后最大的固定偏移量（`Europe/Berlin` → `"+02:00"`、`America/New_York` → `"-04:00"`）并在报告中说明，确保新文本绝不倒退回 4.x 写过的文本。冬季时文本时间会快于当地墙钟，旧的冬季 4.x 文本解码出的时间也会偏早。Snowflake 保留原时区（数值 ID 仍唯一），并在报告中提示。
- **分组 pattern 与周期**：`plan` 将 4.x 分组 key 重排为 5.0 预设（`yyMMdd` → `yyyyMMdd`），`config` 则把 `group.pattern` 写入 `period` 编解码器项的 `pattern`，使分组文本 ID 保持 4.x 写法（`TO-261124-1`）。**5.0 周期由 `group.pattern` 决定，不由 `group.by` 决定**：`by: year_month_day` 配 `yyMM` 按月计数（`period: YEAR_MONTH`）。没有对应 5.0 周期的 pattern（不含年份、按周/季度、无日期字段）、随区域设置歧义的 pattern（`YYYY-'W'ww-e`、`yyyyMMMMM`）或比 `group.by` 更细的 pattern 会被 `config` 拒绝（`plan` 警告）；`YYYYMMdd` 可在文件副本中改为 `yyyyMMdd` 后交给 `plan`、`apply` 与 `config`（避开跨年周）。
- **拒绝不等价的布局与编解码器**：`cosid.generator` 中 `timestamp-bit + sequence-bit > 63` 或总位数 `≤ 63`，以及 `to-string` 中 `pad-start: true` 且 `char-size < 19` 的配置会被拒绝。
- **独立命名空间的 snowflake 与号段**：snowflake 转换为命名 machine（[见下文](#共享的-cosidgenerator-命名空间)）；号段需要 `confirmedExclusive` 或 `--confirm-exclusive`（[见下文](#多个服务共用的号段计数器)）。

::: warning 曾使用 5.0.0 至 5.1.1 的 `cosid-migration` 迁移？
这些版本会静默误读部分配置。请使用 5.1.2 及以上版本复核：对旧 plan 与 result 执行 `verify`，对旧 4.x 文件执行 `config` 输出到新 `--output`，并与正在运行的 5.0 配置对比：

- 含 `on-profile` 的多文档文件被全部合并（可能混入其他 profile 的槽位、epoch 或命名空间）。
- 比 `group.by` 更粗的 `group.pattern`（如 `year_month_day` 配 `yyyyMM`）被写成 `YEAR_MONTH_DAY`，导致每天从 1 重新开始。
- 无 `--layout-config` / `--group-pattern` 时的 `yyMM` 或 `yyMMdd` key 将 `2612` 误判为 2612 年，导致 5.0 在 2026 年 12 月从 1 开始（新版 `verify` 可检出）。

若两者有差异，**切勿**直接覆盖上线：

- **epoch**：若新 epoch 早于正在运行的 5.0，立即切换；若 5.0 已在使用更早的 epoch，必须保留（切向更晚的 epoch 会撞上 5.0 自己发过的 ID）。
- **机器槽位**：先停止所有实例，再部署新配置。
- **命名空间**：停止所有实例，等待上一个 5.0 ceiling（`ttl + tolerance`，默认 31s）过期，将正确命名空间中的号段推进到 5.0 发过的所有 ID 之上，再用新配置启动。
- **误读的 key**：停止 5.0，用新版工具重新执行 `plan` 与 `apply`，再部署新配置。
- **周期**：停止 5.0，查出当月各天 key 中最大的 `next_value`（例如 JDBC `select max(next_value) from cosid_range where range_key like 'shop/order/202612__';`；见[存储后端](../backends/index.md)），用新版工具重新 `plan` + `apply`（未封存时加 `--gap <最大值>`），将当月的 `initial-offset` 设为 ≥ 该最大值，并在当月结束后移除 `initial-offset`。
:::

4.x `CosIdGenerator` 属性映射：

| 4.x `cosid.generator.*` | 5.0 `cosid.generators.<name>.*`（策略 `cosid80`） |
|---|---|
| `type: radix62` / `radix36` / `friendly` | `codec[0]`：`radix: { radix: 62 }` / `radix: { radix: 36 }` / `friendly` |
| `timestamp-bit`（44）、`machine-bit`（20）、`sequence-bit`（16） | `time-bits`、`node-bits`、`seq-bits`（默认相同） |
| `sequence-reset-threshold`（32767） | `seq-reset-threshold`（超出序列最大值时钳制为最大值） |
| `zone-id` | `codec[0].friendly.zone`（会回拨时钟的时区转为固定偏移量） |
| `pad-start`（`true`，仅 friendly） | `codec[0].friendly.pad-start`（`true`） |
| `namespace` | `machine: generator` + `cosid.machines.generator.namespace`（[见下文](#共享的-cosidgenerator-命名空间)） |

其他键：`cosid.metrics.generated.enabled` 保留 4.x 名称。关闭全部指标（4.x `cosid.metrics.enabled`）请设置 `management.metrics.enable.cosid: false`。健康检查贡献者为 `cosid`（`/actuator/health/cosid`、`management.health.cosid.enabled`）。任何未知的 `cosid.*` 键都会导致启动失败。

### 6. 启动 5.0

使用转换后的配置与 5.0 依赖（见下文）部署。第一个时间型 ID 会等待时钟越过 `W`（最多约 `sourceSkew`）。

### 之后：清理旧周期

运行时周期 key 只封存、不删除（D23）。物理删除必须严格离线执行（**停止所有 5.0 实例**）：

```bash
java -jar cosid-migration.jar purge --to jdbc:… --namespace shop --before 20250101 --dry-run
java -jar cosid-migration.jar purge --to jdbc:… --namespace shop --before 20250101 --confirm-stopped
```

`purge` 仅删除与 `--before`（`yyyy`、`yyyyMM` 或 `yyyyMMdd`）周期长度相同且严格早于 `--before` 的已封存 key；未封存的 key 会保留并列出。所有命令的退出码：`0` 成功，`1` 检查失败或中止，`2` 用法错误。

## 不用工具的停机迁移

**`cosid-migration` 仍是推荐路径**：它负责静默期观察、封存 4.x 计数器、写入下界 `W` 以及验证 M1–M3。简单部署也可以在停机窗口内手工迁移，由操作者自行保证 M1–M3。

### 何时可以手工迁移

仅当命名空间内的**每一个**生成器都满足以下条件之一时可行：

- **布局不变的时间型生成器**：Snowflake 或 CosIdGenerator，沿用 4.x 默认 epoch、时间单位与位宽（5.0 预设与之一致）。
- **普通（非周期）号段**，含 `__share__`（5.0 的 `default`）。带独立 `namespace` 的 4.x 号段仅在[没有其他服务共用](#多个服务共用的号段计数器)时可行。

以下场景**必须使用工具**：

- 周期（分组）号段（`initial-offset` 会作用于每个新建周期 key，破坏按天/月从 1 重置的语义）。
- 自定义布局或自定义 epoch（包括自定义 epoch 的秒级 Snowflake）。
- key 数量多，或需要静默期检测、自动封存与 `verify` 保障。

与使用工具一样，启动 5.0 前必须先停止所有 4.x 实例。

### 时间型生成器

1. **停止所有 4.x 实例**并记录停机时刻。任何遗漏且与 5.0 拿到同一机器号的 4.x 实例都会导致重号。
2. **保持停机**不少于主机间最大时钟偏差（计入 4.x 允许的 10s 主机超前量），且**至少 1 分钟**。
3. **核对每台主机的 NTP 同步状态**（`chronyc tracking`、`timedatectl`），确保偏差在停机时长内。
4. 使用 `StaticSlot` 时，可额外设置 `not-before`，让时钟落后的主机等待越过下界后再发号：

   ```yaml
   cosid:
     machine:
       static:
         not-before: 2026-11-01T02:00:10Z   # 停机时刻 + 最大时钟偏差
   ```

5. **Friendly 模式的 `CosIdGenerator`（`type: friendly`）**：将 5.0 的 `zone` 设为 4.x 的 `zone-id`（或服务器系统时区）；若该时区会回拨时钟，则设为今后最大的固定偏移量（例如 `Europe/Berlin` 设为 `"+02:00"`）。绝不要设成落后于 4.x 的时区或偏移量。
6. **启动 5.0。**

::: warning 时钟落后的主机不会被自动拦截
不用工具时，5.0 租约槽位初始 `next_floor = 0`：时钟落后超过停机时长的主机不会被阻塞，可能与 4.x 时间范围重叠。租约模式仅靠停机时长与 NTP 核对保护。
:::

### 普通号段

1. **停止所有 4.x 实例。**
2. **读取每个号段的 4.x `last_max_id`**（share 为 `__share__`）：

   | 4.x 后端 | 位置 | 读取方式 |
   |---|---|---|
   | JDBC | 表 `cosid`，`name = '{ns}.{name}'` | `select last_max_id from cosid where name = 'shop.order';` |
   | Redis | 字符串 `cosid:{ns.name}.adder` | `GET "cosid:{shop.order}.adder"` |
   | MongoDB | 集合 `cosid`，`_id = '{ns}.{name}'` | `db.cosid.findOne({_id: "shop.order"}).lastMaxId` |
   | ZooKeeper | 节点 `/cosid/{ns}.{name}`（8 字节大端整数） | 使用 `cosid-migration plan` 读取（`zkCli` 无法解码二进制长整型） |

3. **（建议）手工封存**：原子增加 `2^40`（`1099511627776`），并计算 `last_max_id = sealed − 1099511627776`：

   | 4.x 后端 | 手工封存 |
   |---|---|
   | JDBC | 在同一事务中：`update cosid set last_max_id = last_max_id + 1099511627776 where name = 'shop.order';` 然后 `select last_max_id from cosid where name = 'shop.order';` |
   | Redis | `INCRBY "cosid:{shop.order}.adder" 1099511627776` |
   | MongoDB | `db.cosid.findOneAndUpdate({_id: "shop.order"}, {$inc: {lastMaxId: NumberLong("1099511627776")}}, {returnDocument: "after"})` |
   | ZooKeeper | 无可用 shell 命令；需要封存请使用 `cosid-migration` |

4. **为每个 5.0 生成器设置 `initial-offset = last_max_id + 1`**（见[生成器配置](../../reference/config/generators.md)；share 对应 `default`）：

   ```yaml
   cosid:
     namespace: shop
     generators:
       order:
         strategy: segment
         store: main
         initial-offset: 120001   # 4.x 的 last_max_id 为 120000
   ```

5. **启动 5.0。**

::: warning `initial-offset` 仅对新 key 生效
`initial-offset` 只在 5.0 首次创建该 range key 时起作用。必须在 **5.0 首次启动前**配置好，并确认 5.0 存储中尚未存在该 key。
:::

## 回滚

先停止该命名空间下的所有 5.0 实例：回滚时 4.x 与 5.0 同样绝不能同时运行。

- **已封存号段——仅限既有 key**（未使用 `--no-seal-source` 的 `apply`，或已手工封存）：`apply` 仅封存运行时 4.x 存储中已存在的 key（列于 `apply-result.json`）。只要 5.0 在每个 key 上预留的号少于 `2^40`，4.x 可直接沿用这些 key。**封存不保护 `apply` 之后由 5.0 新建的 key**（见下一条）。
- **迁移后 5.0 新建的号段 key（无论是否封存）**：若 5.0 运行期间打开了任何新的 range key——例如周期号段跨入的新一天、新一月或新一年，或 `apply` 时 4.x 存储中尚不存在的普通号段（`--allow-new` 或后续新增）——**切勿直接启动 4.x**。由于 4.x 中不存在这些 key，启动 4.x 会按配置 offset（默认 `0`）自动初始化并重发 5.0 已发出的 ID（因 `config` 保留了 4.x 分组文本格式，字符串 ID 会直接冲突）。

  启动 4.x 之前，检查 5.0 存储中该命名空间下所有未在 4.x 封存的 range key（JDBC/MongoDB 的 `cosid_range`、Redis 的 `cosid:{<ns>/*}`、ZooKeeper 的 `/cosid/range/<ns>/…`；见[存储后端](../backends/index.md)），读取其 5.0 `next` 值，并在 4.x 存储中将对应计数器初始化为**不小于 `next`**（或 `next + 1099511627776`）：

  | 4.x 后端 | 初始化缺失的 4.x 计数器（`<next>` ≥ 5.0 `next`，或 `next + sealGap`） |
  |---|---|
  | JDBC | `insert into cosid (name, last_max_id, last_fetch_time) values ('shop.order@20261225', <next>, 0);` |
  | Redis | `SET "cosid:{shop.order@20261225}.adder" <next>` |
  | MongoDB | `db.cosid.insertOne({_id: "shop.order@20261225", lastMaxId: NumberLong("<next>"), lastFetchTime: NumberLong("0")})` |
  | ZooKeeper | 在所有 4.x 与 5.0 实例停止时，通过 ZooKeeper 客户端（Curator `create().creatingParentsIfNeeded().forPath(...)`）创建 `/cosid/shop.order@20261225` 并写入 8 字节大端值 |

  使用 4.x 的 key 命名：普通号段为 `{ns}.{name}`（share 为 `{ns}.__share__`，使用过 `--rename` 取原名，独立命名空间取原 4.x 命名空间），周期号段为 `{ns}.{name}@{groupKey}`，其中 `{groupKey}` 按 **4.x 的 `group.pattern`** 格式化（如 `yyyyMMdd` 为 `20261225`，`yyMMdd` 为 `261225`）。
- **未封存号段**（`apply --no-seal-source` 或未封存的手工迁移）：**切勿直接启动 4.x。** 4.x 会从 `last_max_id` 继续取段，与 5.0 从 `last_max_id + 1` 发出的 ID 重叠。先将所有已迁移的 4.x 计数器推进到 5.0 预留值之上（预留少于 `2^40` 时加 `2^40`，否则设为 ≥ 5.0 `next`），并按上文初始化 5.0 新建的 key：

  | 4.x 后端 | 推进已迁移的 4.x 计数器 |
  |---|---|
  | JDBC | `update cosid set last_max_id = last_max_id + 1099511627776 where name = 'shop.order';` |
  | Redis | `INCRBY "cosid:{shop.order}.adder" 1099511627776` |
  | MongoDB | `db.cosid.updateOne({_id: "shop.order"}, {$inc: {lastMaxId: NumberLong("1099511627776")}})` |
  | ZooKeeper | 在所有 4.x 与 5.0 实例停止时，通过 ZooKeeper 客户端（Curator `setData`）向 `/cosid/shop.order` 写入 8 字节大端值 |

- **时间型 ID**：等待最后一个 5.0 ceiling 过期（租约 `ttl + tolerance`，默认 `31s`）后再启动 4.x。
- **Friendly 模式的 `CosIdGenerator` 时区**：若 5.0 使用了不同于 4.x 的时区（固定偏移量或 `--zone`），先将所有 4.x 服务器的 `cosid.generator.zone-id` 改为同一时区（YAML 中写 `"+02:00"`，`.properties` 中不加引号），或在 ceiling 之外再等待该偏移差值。

## 共享的 CosIdGenerator 命名空间

- **共享的 `cosid.generator.namespace` 在迁移各服务前先单独迁移一次。** 当 4.x 将 `cosid.generator.namespace` 设为不同于 `cosid.namespace` 的值时，5.0 将其映射为命名 machine `cosid.machines.generator`：
  1. 单独迁移共享命名空间一次：`plan --namespace <shared> --layout-config <service.yaml>`，然后 `apply`。默认将 5.0 槽位放在节点空间顶端（`2^node-bits − 2^bits`；可用 `--slot-offset` 覆盖），并报告 `headroom`（保留 4.x 位宽时 `guaranteed: false`）。`slot-offset > 0` 时 4.x 可继续运行，各服务逐个切换（保持 4.x 实例数低于 `slot-offset`；`verify` 会校验）。传入 `--slot-offset 0` 可在停止全部共享服务后一次性切换。
  2. 照常迁移各服务：第 1 步完成前 `apply` 会拒绝，`config` 会写出 `cosid.machines.generator` 与 `machine: generator`。所有共享服务必须使用相同的 `bits`、`tolerance`、`slot-offset` 以及（friendly 文本的）`zone`。
- **独立命名空间的 snowflake 按同样方式迁移。** 带独立 `namespace` 的 4.x snowflake 映射为 `cosid.machines.<规范化命名空间>` 与 `machine: <name>`。在各服务之前先单独迁移该命名空间。其槽位位数默认等于其 `machine-bit`（默认偏移 `0`，一次性停机切换；调小 `--slot-bits` 可留出滚动迁移 `--slot-offset` 空间）。

## 多个服务共用的号段计数器

4.x 中写同一张表的多个服务通过 `cosid.segment.provider.<name>.namespace`（或 `cosid.segment.share.namespace`）共用一个计数器。5.0 号段没有独立命名空间（`{cosid.namespace}/{name}`），随各服务分别迁移会把 `shared.order` 拆分为 `svc-a/order` 与 `svc-b/order` 导致重号。因此 `plan` 会警告，`apply` / `config` 会拒绝直至你明确选择：

- **没有其他服务共用**：向 `apply` 传入 `--confirm-exclusive <4.x 命名空间>`（使用 5.1.2 之前的结果文件时也要传给 `config`）。唯一例外是拥有相同 `cosid.namespace` 且用同一份 `apply-result.json` 经 `config` 转换的服务。`plan` 与 `apply` 必须带上包含这些定义的 `--layout-config`。
- **有其他服务共用**：将该共享命名空间单独迁移一次：
  1. 停止所有使用该计数器的 4.x 服务。
  2. 编写 `shared.yaml`：`cosid.namespace: shared`、各服务的 `cosid.segment.distributor`，以及所有放在 `shared` 中的号段（不含 `__share__` 时写 `cosid.segment.share.enabled: false`）。
  3. 执行 `plan --namespace shared --layout-config shared.yaml`、`apply`、`verify` 与 `config --input shared.yaml`：`shared.order` → `shared/order`，不会拆分也无需 `--confirm-exclusive`。
  4. 从各服务的 4.x 配置中移除这些定义（移除 share 时必须显式写 `cosid.segment.share.enabled: false`），照常迁移剩余配置。
  5. 在 5.0 中统一从 `cosid.namespace: shared` 的生成器取号（直接用于 `cosid.namespace: shared` 的应用、在代码中另建一个非 Spring 托管的 `CosIdRuntime`，或通过 [cosid-server](../server.md#由服务端发号) 集中发号）。

若 5.0 已运行后才看到 `verify` 的警告，请核查其他所有服务的 4.x 配置中是否在该命名空间下存在同名号段（5.0.0–5.1.1 的工具曾静默拆分这类计数器）。

## 静态代码中取号

5.0 移除了全局单例（不再有 `DefaultIdGeneratorProvider.INSTANCE`，D17）：

1. **注入生成器 Bean**：`default` 是主 `IdGenerator` Bean，每个命名生成器都以自身名称注册为 Bean（`@Qualifier("order") IdGenerator`）。
2. **确需静态调用时**（实体构造器、静态工具类），由应用自行维护一个 holder，在上下文就绪后绑定、关闭时清空：

```java
@Component
public class Ids implements SmartInitializingSingleton, DisposableBean {
    private static volatile IdGenerator generator;
    private final IdGenerator injected;

    public Ids(IdGenerator generator) {          // 名为 default 的生成器，即主 IdGenerator Bean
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

   上下文启动前或关闭后调用会清晰失败，而不会访问已关闭的运行时。若同一 JVM 存在多个 Spring 上下文，请为每个上下文保留独立 holder（或避免静态 holder）。
3. **不使用 Spring 时**：调用 `CosIdRuntime.start` 的代码持有运行时（并负责关闭它），将生成器传递给调用方。

## Artifact 与代码

| 4.x | 5.0 |
|---|---|
| 带 Gradle feature variants 的 `cosid-spring-boot-starter` | `cosid-spring-boot-starter` + `cosid-store-<backend>` |
| `cosid-spring-redis`、`cosid-jdbc`、`cosid-mongo`、`cosid-zookeeper` | `cosid-store-redis`、`-jdbc`、`-mongo`、`-zookeeper` |
| proxy 客户端 / proxy 服务端 | `cosid-store-remote` / `cosid-server` 镜像（仅新 API） |
| `cosid-jackson`、`cosid-mybatis`、`cosid-spring-data-jdbc`、`cosid-activiti`、`cosid-flowable`、`cosid-axon` | 同名 artifact（D29），各自只依赖 `cosid-core` 与对应的三方库 |
| `cosid-jackson` 的 `@AsString` | 属性改名（`value` → `codec`、`radixCharSize` → `width` 等；见 [Jackson](../integrations/jackson.md#从-4-x-迁移)）；仅支持 Jackson 3 |
| `cosid-accessor` | `cosid-core`（`me.ahoo.cosid.accessor`） |
| `cosid-test` | `cosid-store-tck` |
| `cosid-dependencies` | `cosid-bom` |
| `cosid-sharding` | `cosid-sharding`（`ShardingRange` 取代 Guava `Range`） |
| Java 17 | **Java 21**，Spring Boot 4.2.1+（5.0.0–5.1.1 为 4.1.2+） |

| 4.x API | 5.0 |
|---|---|
| `SnowflakeId`、`MillisecondSnowflakeId`、`SecondSnowflakeId`、`ClockSync*`、`StringSnowflakeId` | `IdGenerator` Bean；`TimeBasedGenerator`、`Layout`、`ClockRegressionPolicy`；文本经编解码器输出 |
| `SegmentId`、`SegmentChainId`、`DefaultSegmentId` | 带 `BatchPolicy` 的 `SegmentGenerator` |
| 分组号段、`generateGrouped` | `PeriodicSegmentGenerator`、`GroupedId` |
| `CosIdGenerator`（Radix62 / Friendly） | `cosid80` + `PartsCodec` |
| `IdConverter` 系列 | `IdCodec`：`Radix`、`Friendly`、`DatePrefix`、前缀 / 后缀 |
| `SnowflakeIdStateParser` | `Layout.unpack`、`Friendly.decode` |
| `IdGeneratorProvider`、`DefaultIdGeneratorProvider.INSTANCE`、share | `CosIdRuntime`、名为 `default` 的生成器（[静态代码中取号](#静态代码中取号)） |
| `IdGeneratorProvider.set(name, generator)` | `strategy: custom` + `ref: <bean>`（`GeneratorSpec.Custom`），或在 `RuntimeSpecCustomizer` 中用 `GeneratorSpec.Instance` |
| `MachineIdDistributor` 系列、guarder、`~/.cosid-machine-state` | `cosid.machine.leased` / `static`（[槽位租约](../concepts/slot-lease.md)） |
| `IntegerIdGenerator`、`UncertaintyIdGenerator`、`LazyIdGenerator` | `IdGenerators.toInt`、`.uncertain`、`.lazy` |
| `IdGenerator.generateAsString()`、`idConverter()` | `runtime.stringGenerator(name)`、`runtime.text(name)`、`runtime.get(name, IdCodec.class)`。**默认文本变化**：4.x 默认使用补零到 11 位的 radix 62；5.0 无 codec 时输出十进制（`config` 会为 Spring 写出 radix 62；代码中请用 `CodecSpec.Radix(62, 11, true)`） |
| `me.ahoo.cosid.annotation.@CosId` | `me.ahoo.cosid.accessor.@CosId` |
| `CosIdEventListener` | `GeneratorListener`（`RuntimeOptions.listener`） |
| `Stat`、`Statistical` | `CosIdRuntime.describe()`（`GeneratorInfo`） |
| `UuidGenerator`（随机 UUIDv4） | `IdGenerators.uuid()`；时间有序 UUID 请用 `strategy: uuidv7`（[生成器](../../reference/config/generators.md#uuidv7)） |
| `CosIdStoreProvider` | `StoreProvider` |
| `Customize*Properties` | `RuntimeSpecCustomizer` |
| Actuator 对生成器的 DELETE | `cosid.generators.<name>.disabled: true` |
| `guarder.fail-fast: false` | 已移除：它以唯一性换取可用性（P1） |
