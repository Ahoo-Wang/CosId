# 从 4.x 迁移到 5.0

5.0 不保留任何兼容代码（D1）：API、配置、存储格式都不兼容。唯一的桥梁是离线工具 **`cosid-migration`**。
它读取 4.x 数据，写入 5.0 数据，保证新 ID 永远不会与 4.x 已发出的 ID 冲突，并转换配置。

::: danger 不允许新旧混跑
4.x 与 5.0 **绝不在同一命名空间中运行**，哪怕一瞬间也不行。该命名空间的每个 4.x 实例都在迁移前停止，5.0 在迁移后启动。
这不是滚动升级。
:::

简单的部署也可以不用工具，停机后手工迁移，见[不用工具的停机迁移](#不用工具的停机迁移)。

## 工具的保证

| # | 约束 | 方式 |
|---|---|---|
| M1 | 号段：5.0 的第一个区间位于 4.x 预留过的一切之后 | 按 key，`next = lastMaxId + 1 + gap` |
| M2 | 时间型 ID：5.0 的第一个时间戳晚于所有 4.x 时间戳 | 命名空间的每个槽位都设置 `next_floor = W` |
| M3 | 5.0 与 4.x 的时间型 ID 绝不在同一列中相遇 | 保留 4.x 的布局与 epoch（D16）；`plan` 检查自定义的布局 |

`W = max(T_apply, T4 + 1s) + sourceSkew`：`T_apply` 是 `apply` 写入时目标存储的时钟，`T4` 是 4.x 机器号记录中的最大时间戳，
`sourceSkew`（10s）是 4.x 允许的时钟偏差。迁移后第一个时间型 ID 要等到时钟越过 W，最多约 `sourceSkew`。

## 获取工具

`cosid-migration.jar` 是一个可执行的 fat jar（Java 21），附在 release 中，也可以通过
`./gradlew :migration:shadowJar` 构建（`migration/build/libs/cosid-migration.jar`）。

```bash
java -jar cosid-migration.jar --help
```

源与目标可以是不同的存储类型（Redis → JDBC、MongoDB → ZooKeeper……）：

| 位置 | 读取的 4.x 数据 | 写入的 5.0 数据 |
|---|---|---|
| `jdbc:<url>`，选项 `user`、`password` | `cosid(name, last_max_id)`、`cosid_machine` | `cosid_range`、`cosid_slot`、`cosid_namespace`（`initSchema=true` 会创建它们） |
| `redis://` / `rediss://`，选项 `cluster=true` | `cosid:{ns.name}.adder`、`cosid:{ns}:*` 机器号 key | `cosid:{key}`、`cosid:{ns}:meta`、`:slot`、`:free` |
| `mongodb://`，选项 `database` | `cosid`、`cosid_machine` | `cosid_range`、`cosid_namespace`、`cosid_slot` |
| `zookeeper://host:port[/chroot]` | `/cosid/{ns}.{name}`、`/cosid/{ns}/…` | `/cosid/range/{key}`、`/cosid/slot/{ns}/…` |

密码在每条命令中通过 `--from-option password=…` / `--to-option password=…`，或 `COSID_MIGRATION_FROM_PASSWORD` /
`COSID_MIGRATION_TO_PASSWORD` 提供。它们永远不会写入 `plan.json`。

## 操作手册

### 1. 停止所有 4.x 实例

停止该命名空间的**每一个** 4.x 实例：包括只用号段的服务，以及不留下机器号记录的 Manual 或 StatefulSet 实例。
工具无法证明它们都已停止，因此从三个方面保护你：由你确认（`--confirm-stopped`）、观察变化（静默期）、封存源数据（第 3 步）。

### 2. 规划（只读）

```bash
java -jar cosid-migration.jar plan \
  --from redis://redis-4x:6379 \
  --to jdbc:mysql://db/cosid --to-option user=cosid \
  --namespace shop \
  --layout-config application.yaml     # 4.x 配置：布局、分组模式、share
```

阅读报告。它列出每个 key 及其新 key 与新值、`NOT MIGRATED` 的 key 及原因、W 的估计值、布局检查与警告。
按要求修正后再次规划：

- `--profile <name>`：生产中同一个 4.x 进程里同时生效的每个 Spring profile 各写一次；生产不指定 profile 时写 `--profile default`。文件中有带
  `spring.config.activate.on-profile` 的文档（YAML 的 `---`，`.properties` 的 `#---`）并且设置了 `cosid.*` key 时必须给出。匹配的文档按
  Spring Boot 的方式合并，报告列出合并与排除的文档。不给出时这样的文件会被拒绝：其他 profile 的文档会带来它的机器号、epoch 或命名空间。
  `apply` 与 `config` 要给出相同的 profile。
  - **不要把不同部署的 profile 写在一起**（一个部署用 `eu`，另一个用 `us`）：后面的文档会覆盖前面的，所有部署都会得到它的机器号。请为每个部署各执行一次
    `config`，使用它自己的 `--profile` 与 `--output`。只要命名空间、存储与分组 pattern 都相同，`plan` 与 `apply` 只需执行一次。
    布局可以不同：每个部署保留自己的布局，`config` 会给出警告。
  - 文件用占位符激活 profile 时（`spring.profiles.active: ${STAGE:prod}`，或由 Maven 填写的 `@..@`），请写出生产实际的 profile，不要写 `default`；
    或者传入写明取值的副本；对 `@..@` 来说就是构建出的 jar 中的那个文件。
  - 带 `on-cloud-platform` 的文档是否生效无法判定。它设置了 `cosid.*` key 时，请传入一个副本：保留在生产中生效的文档并去掉该条件，删除其余带该条件的文档。
  - 只读取你指定的文件，不读取旁边的 `application-<profile>.yaml`。
- `--rename old=new`：不是合法 5.0 生成器名（不能含 `/`）的 4.x 名字，或你想改的名字。4.x 的 share `__share__` 变为 `default`。
- `--group-pattern name=yyyy-MM-dd`：分组键不是 2013 到 2099 年的 5.0 预设（`yyyy`、`yyyyMM`、`yyyyMMdd`），并且 `--layout-config` 没有给出其
  pattern 的分组号段。`2612` 在 `yyMM` 中是 2026 年 12 月，没有 pattern 时会列为 `NOT MIGRATED`。它的 key 会被重新格式化为
  同粒度的预设。**每个周期都会迁移，包括过去的周期**，因为 4.x 使用服务器的默认时区。
- `--group-locale fr-FR`：分组格式含文本（如 `MMM`，法语为 `2026-nov.`）时，4.x JVM 的默认格式区域设置；默认为 root。plan 会记录它供 apply 使用。
- `--slot-bits`（4.x 的 `machine-bit`，默认 10）、`--tolerance`（1s）：5.0 命名空间的槽位参数。
- `--machine-from <4.x 存储>` 与 `--machine-to <5.0 存储>`：4.x 把机器号放在与号段不同的存储里时（`cosid.machine.distributor.type`
  与 `cosid.segment.distributor.type` 不同），两个都要指定；`plan` 会用 `--layout-config` 比对，未声明的拆分会被拒绝。
- `--target-config application-5.yaml`：已经写好的 5.0 配置；布局检查改用它，而不是转换出来的 4.x 布局。
- 账号选项：`--from-option user=…` / `--to-option user=…`，也可以写 `username`（与 5.0 JDBC 存储的名字一致）；
  `password`（或环境变量 `COSID_MIGRATION_FROM_PASSWORD` / `_TO_PASSWORD`）不会写入 `plan.json`。
- `--to-option rangeTable=ids_range` 这类存储选项按 5.0 存储的规则校验：不区分大小写，忽略 `-` 与 `_`（`range-table` 即 `rangeTable`），
  未知或拼错的键直接拒绝，数据不会落进 5.0 不读的默认表。

全部选项及其防护作用见[工具的 README](https://github.com/Ahoo-Wang/CosId/blob/main/migration/README.md#commands)。

key 映射：`{ns}.{name}` → `{ns}/{name}`；分组的 `{ns}.{name}@{groupKey}` → `{ns}/{name}/{period}`。

### 3. 应用

```bash
java -jar cosid-migration.jar apply --plan plan.json --confirm-stopped --layout-config application.yaml
```

1. **静默期**：对每个源 key 与机器号记录做快照，等待 `--observe`（2 分钟），再次读取，**任何变化都会中止**：说明仍有 4.x 实例在运行。
2. **封存源数据**（默认开启；`--no-seal-source` 关闭）：每个 4.x 号段做一次 `2^40` 的原子自增（`--seal-gap`；多次运行请保持一致），
   并从封存后的值读取 `lastMaxId`。被遗漏的 4.x 实例会拿到远高于 5.0 的区间，`verify` 会报告它。
3. **写入目标**：把每个 5.0 key 提升到 `next`，记录 `{limit, tolerance, slotOffset}`，并以 `next_floor = W` 准备每个槽位。目标值只升不降
   （`max(current, planned)`）。

在 Redis 上，这几步写入（封存、提升、准备槽位）之后，如果写入的节点有副本，就执行 `WAIT 1` 等待副本确认；
5 秒内没有副本确认，或期间连接断开时，`apply` 报错停止，因为此时发生 failover 可能丢掉这次写入。确认 Redis 及其复制正常后再运行一次 `apply` 即可；
封存因此失败的号段会再封存一次，它的第一个 5.0 ID 可能再上移一个封存间隔。

`apply` 的其他选项：

- `--allow-unmigrated <ns>.<name>`：计划中有 `NOT MIGRATED` 的 key（5.0 读不了的分组模式、含 `/` 的名字）时 `apply` 会中止；
  逐个列出你接受不迁移的 key。它在 4.x 中的值不会带过来，所以不能让任何 5.0 生成器发出同一批 ID。
- `--gap <n>`（0）：每个 5.0 key 从 `lastMaxId + 1` 再加 `n` 开始，是在封存之外自己选的余量。
- `--confirm-exclusive <4.x 命名空间>`：号段的 `namespace` 与 `cosid.namespace` 不同时，`apply` 会拒绝执行，直到你声明没有其他服务从这些号段取号。
  请先阅读[多个服务共用的号段计数器](#多个服务共用的号段计数器)。
- `--target-config`、`--layout-config`、`--profile`：同 `plan`，用于再次检查。`--machine-from` / `--machine-to` 指定的机器号存储从计划中读取，
  `--machine-from-option` / `--machine-to-option` 用于再次提供它们的选项（如密码）。

`apply` 是幂等的。如果中途停止（崩溃、超时），再运行一次即可。当某个 5.0 运行时已在该命名空间持有槽位，或命名空间的槽位参数不同时，
它会拒绝执行。结果文件 `apply-result.json` 包含 `T_apply`、W 和 `notBefore`（ISO-8601 格式的 W）。

### 4. 验证

```bash
java -jar cosid-migration.jar verify --plan plan.json --result apply-result.json
```

它再次读取两边的存储，检查 M1–M3，以及封存后没有任何 4.x 号段或机器号记录发生变化。退出码 `1` 表示存在问题。
5.0 启动后该检查依然有效。若出现关于独立命名空间号段的 `WARNING`，说明结果文件来自 5.1.2 之前的工具，没有记录“没有其他服务从中取号”：
[请核对](#多个服务共用的号段计数器)。

### 5. 转换配置

```bash
java -jar cosid-migration.jar config --input application.yaml --result apply-result.json \
  --output application-5.yaml --zone Asia/Shanghai
```

4.x 的 `cosid.*` 配置被转换为 5.0 模型。**所有无法原样转换的内容都以注释形式放在输出文件顶部：请逐条审阅。**
每个号段生成器都必须在结果文件中有对应的 key，周期号段要有一个属于自己周期的 key（`yyyy`、`yyyyMM` 或 `yyyyMMdd`），否则失败；
4.x 从未发过号的生成器用 `--allow-new <generator>` 指定。文件含有只在部分 profile 下生效的文档时，与 `plan` 一样用 `--profile` 指明 profile。
静态槽位会从结果中得到 `not-before: W`。4.x 的 proxy 配置变为一个 `remote` 存储（`baseUrl`、`token`、`connectTimeout`、`requestTimeout`）。

**`--zone` 是 4.x 服务器所在的时区。** 4.x 配置没有写明时区时才用到它：分组号段，以及没有设置 `cosid.snowflake.zone-id` 或 `cosid.generator.zone-id`
的 friendly 文本。不给出时，`config` 取运行它的这台机器的时区，并在报告中写明。对 friendly 的 CosIdGenerator，写错时区会重号：如果写成比服务器更靠后的时区
（例如服务器在 `Asia/Shanghai`，却写成 UTC），5.0 会写出 4.x 已经写过的本地时间，而文本就是完整的 ID。

- **存储以 `apply` 实际写入的为准**，即结果中的 `target` 与 `machineTarget`：类型、JDBC 表名选项（`rangeTable`、`slotTable`、
  `namespaceTable`）、Mongo `database`、Redis `cluster` 与 ZooKeeper 连接串，口令一律不写。迁移到另一种类型（例如 Redis 到 JDBC）后，
  应用需要那种存储的模块和客户端（`jdbc` 是 `DataSource`），而不是 4.x 的；报告会写明，并丢弃旧类型的 4.x 选项。每个迁移过的普通号段
  还会写 `initial-offset`，即迁移后的下一个值：万一 5.0 打开的存储里没有迁移过的 key，它们也从所有 4.x 号之后开始，而不是从 1 开始。
- **4.x 的存储选项**在 5.0 有对应时照转：`redis.wait-replicas: N` 写成 `wait: N`（WAIT N 个副本），`jdbc.fetch-plan` 写成 `fetchPlan`，
  `mongo.write-concern` 写成 `writeConcern`，`cosid.zookeeper.retry` 的 Curator 重试（`base-sleep-time-ms`、`max-retries`、`max-sleep-ms`）
  写成 `retry.baseSleepTime`、`retry.maxRetries`、`retry.maxSleep`。
- **Friendly 文本。** 4.x 的 `snowflake_friendly` 转换器与 `@AsString(FRIENDLY_ID)` 不给节点号和序列补零（`…-1-5`），5.0 的 `friendly`
  默认补零（`…-0001-0005`）。`config` 会写 `pad-start: false`，文本保持原样；代码中给 `@AsString` 写 `padStart = false`。两种形式都能解析。
- **会回拨时钟的时区中的 friendly 文本。** 文本不含时区偏移，在重复的那一小时里两个 ID 可能得到同一文本。CosIdGenerator 的 ID 就是文本，5.0
  不会用这样的时区启动：`config` 写出该时区今后的最大偏移（`Europe/Berlin` 为 `+02:00`，`America/New_York` 为 `-04:00`）并写进报告。
  这样新文本不会等于 4.x 写过的文本；更小的偏移做不到这一点，例如对东区改用 UTC。冬季文本显示的时间比当地时钟快，4.x 在冬季写出的文本
  解码出的时间也相应偏早。snowflake 保留原时区，它的数值 ID 仍然唯一；报告会写明文本在那一小时可能重复。
- **分组 pattern。** `plan` 把 4.x 的分组 key 重新格式化为 5.0 预设（`yyMMdd` 的 key 变为 `yyyyMMdd`）；`config` 则把 4.x 的 `group.pattern`
  写成 `period` 项的 `pattern`，分组文本 ID 保持 4.x 的形式（`TO-261124-1`）。5.0 无法读回的 pattern（例如含可选段）做不到这一点：报告会写明，这些 ID 改为预设格式。
- **周期由 pattern 决定，而不是 `group.by`。** 4.x 按分组 key 计数：`by: year_month_day` 配 `yyMM` 实际按月计数，所以 `config` 写出
  `period: YEAR_MONTH` 并写进报告。5.0 没有对应周期的 pattern（不含年份、按周或按季度、不含日期字段）、同一个 key 在不同区域设置下表示不同日期或月份的 pattern
  （`YYYY-'W'ww-e`、`yyyyMMMMM`），以及比 `group.by` 更细、4.x 写不出的 pattern 会被拒绝，`plan` 也会给出警告：请从文件中去掉该定义，手工编写这个生成器。
  把周所属的年误当作日历年的 `YYYYMMdd` 同样会被拒绝，但有更简单的办法：在文件副本中改写为 `yyyyMMdd`，并把它同时交给 `plan`、`apply` 与 `config`；不要在跨年的那一周迁移。
- **独立命名空间的 snowflake** 会得到一个命名 machine（[见下文](#共享的-cosidgenerator-命名空间)）。
- **独立命名空间的号段**只有在结果文件记录了没有其他服务从中取号，或给出 `--confirm-exclusive <4.x 命名空间>` 时才会转换（[见下文](#多个服务共用的号段计数器)）。

::: warning 已经用 5.0.0 至 5.1.1 的工具迁移过？
这些版本会不加提示地误读部分配置。遇到下列情况，请用 5.1.2 或更新的工具核对：对原来的计划与结果执行 `verify`，对原来的 4.x 文件与结果执行 `config`
（换一个 `--output`），再把输出与 5.0 正在使用的配置比较。

- 文件含有只在部分 profile 下生效的文档（`on-profile`）：所有文档都被合并，机器槽位、epoch 或命名空间可能来自其他 profile。
- `group.pattern` 比 `group.by` 更粗，例如 `year_month_day` 配 `yyyyMM`：周期被写成 `YEAR_MONTH_DAY`，按月的计数每天又从 1 开始。
- 分组 key 是 `yyMM` 或 `yyMMdd`，而 `plan` 既没有 `--layout-config` 也没有 `--group-pattern`：`2612` 被当作 2612 年迁移，5.0 的 2026 年 12 月从 1 开始。
  现在 `verify` 会报告这样的 key。

如果两者不同，5.0 自迁移以来就可能已经再次发出 4.x 的 ID。不要直接换上新的输出：

- **epoch**：新值早于 5.0 正在使用的值时，立即换用新值。如果 5.0 正在使用的值更早，就保留它：它的 ID 已经大于所有 4.x 的 ID，换成更晚的 epoch 后，
  5.0 会再次走到自己发过的 ID 并重复。
- **机器槽位**：先停止所有实例，再换用新的输出。
- **命名空间**：先停止所有实例，并等到 5.0 的最后一个 ceiling 过去（租约 `ttl` 加 `tolerance`，默认 31 秒），再换用新的输出：两个命名空间会分出相同的机器槽位。
  5.0 在错误的命名空间里计数的号段不会跟过来：启动之前，把正确命名空间里的计数移到 5.0 发过的所有号之上，做法同下面的“周期”。
- **读错的 key**：停止 5.0，用新工具重新 `plan` 与 `apply`，再换用新的输出。每个 key 都从 4.x 与 5.0 用它发过的号之后继续，4.x 的计数已封存时大 2^40。
- **周期**：5.0 按天的 key 计数，而 `apply` 只移动 4.x 中已有 key 的月份。迁移之后才开始的月份会从 1 开始，重复这个月里各天发过的号。按年计数时同理。
  1. 停止 5.0，读出当前月份各天 key 中最大的下一个值，JDBC 中为
     `select max(next_value) from cosid_range where range_key like 'shop/order/202612__';`（[其他存储](../backends/index.md)）。
  2. 用新工具重新 `plan` 与 `apply`。使用 `--no-seal-source` 时加上 `--gap <该值>`，它会把每个计数都往上移。
  3. 换用新的输出，并把该生成器的 `initial-offset` 设为该值或更大：没有 key 的月份从这里开始。这个月结束后请去掉它，否则以后每个月都从这里开始。
:::

CosIdGenerator 的键按下表对应（`config` 会写出）：

| 4.x `cosid.generator.*` | 5.0 `cosid.generators.<name>.*`（策略 `cosid80`） |
|---|---|
| `type: radix62` / `radix36` / `friendly` | `codec[0]`：`radix: { radix: 62 }` / `radix: { radix: 36 }` / `friendly` |
| `timestamp-bit`（44）、`machine-bit`（20）、`sequence-bit`（16） | `time-bits`、`node-bits`、`seq-bits`（默认相同） |
| `sequence-reset-threshold`（32767） | `seq-reset-threshold`（默认相同；超出序列范围的 4.x 取值按最大值处理） |
| `zone-id` | `codec[0].friendly.zone`；时区会回拨时钟时为固定偏移 |
| `pad-start`（true，只作用于 friendly 文本） | `codec[0].friendly.pad-start`（true） |
| `namespace` | `machine: generator` + `cosid.machines.generator.namespace`（见[下文](#共享的-cosidgenerator-命名空间)） |

其他键：`cosid.metrics.generated.enabled` 沿用 4.x 的名字。4.x 全部指标的总开关 `cosid.metrics.enabled` 没有对应键：
用 Spring Boot 的指标过滤关闭 `cosid.*` 指标，即 `management.metrics.enable.cosid=false`。健康检查名为 `cosid`（`/actuator/health/cosid`，开关
`management.health.cosid.enabled`）。5.0 不认识的 `cosid.*` 键会导致启动失败。

### 6. 启动 5.0

使用新配置和 5.0 artifact（见下文）部署。第一个时间型 ID 要等到时钟越过 W，最多约 `sourceSkew`。

### 之后：清理旧周期

运行时周期号段的 key 只封存、不删除（D23）。物理删除过去的周期是一个离线步骤，**必须先停止所有 5.0 实例**：store 正在使用的 key，其节点或行不得被删除。

```bash
java -jar cosid-migration.jar purge --to jdbc:… --namespace shop --before 20250101 --dry-run
java -jar cosid-migration.jar purge --to jdbc:… --namespace shop --before 20250101 --confirm-stopped
```

所有命令的退出码：`0` 完成，`1` 检查失败或命令中止，`2` 用法错误。

## 不用工具的停机迁移

**`cosid-migration` 仍是推荐路径**：它会观察 4.x 是否真的停止、自动封存源数据、为时间型生成器写入 floor，并用 `verify` 核对结果。
如果部署足够简单，也可以不用工具，停机后手工迁移。手工迁移没有这些防护，是否满足上面的 M1–M3 完全由你保证。

### 何时可以手工迁移

只有当该命名空间中的**每一个**生成器都属于下列情况之一时才可以：

- **时间型生成器，布局不变**：Snowflake 或 CosIdGenerator，epoch、时间单位和各段位宽都与 4.x 相同，也就是 4.x 的默认值
  （5.0 预设沿用了它们）。
- **普通（非周期）号段**，包括 share（5.0 的 `default` 生成器）。`namespace` 与 `cosid.namespace` 不同的 4.x 号段，只有在[没有其他服务共用](#多个服务共用的号段计数器)时才可以。

以下情况**必须用工具**：

- 周期（分组）号段。手工迁移靠 `initial-offset` 越过 4.x 的值，而 `initial-offset` 是**每个新 key** 的起点；周期生成器每个新周期都是一个新 key，
  于是以后每个周期都会从这个大偏移开始，例如按天从 1 重置的单号不再从 1 开始。
- 自定义布局或自定义 epoch，包括秒级 Snowflake 的自定义 epoch。
- key 很多，难以逐个核对；或者你需要静止观察、自动封存、`verify` 这些防护措施。

与工具一样，4.x 与 5.0 不能在同一命名空间混跑：所有 4.x 实例先停止，5.0 后启动。

### 时间型生成器

1. **停止所有 4.x 实例**，记下最后一个实例停止的时刻（停机时刻）。遗漏的 4.x 实例与 5.0 实例取到同一机器号时，同一时刻会发出相同的 ID，
   而手工迁移不会替你发现它。
2. **保持停机**，时长不少于所有主机之间的最大时钟偏差，且**至少 1 分钟**。4.x 还允许主机比存储快 10s，估算偏差时要算上。
3. **核对每台主机的 NTP 同步状态**（例如 `chronyc tracking`、`timedatectl`），确认时钟偏差在停机时长之内。
4. 使用 StaticSlot 时，可以额外设置 floor：时钟落后的主机会等到越过它才发号。

   ```yaml
   cosid:
     machine:
       static:
         not-before: 2026-11-01T02:00:10Z   # 停机时刻 + 最大时钟偏差
   ```

5. **CosIdGenerator 的 friendly 文本**（`type: friendly`）：把 5.0 编解码器的 `zone` 设为 4.x 写文本所用的时区，即它的 `cosid.generator.zone-id`，
   没有设置时为服务器的系统时区。该时区会回拨时钟时，5.0 不会用它启动：改为它的最大偏移，`Europe/Berlin` 为 `+02:00`。不要设成更靠后的时区或偏移：
   5.0 会写出 4.x 已经写过的本地时间，而文本就是完整的 ID。
6. **启动 5.0**。

原理：布局相同时，时间位于 ID 的最高位，时间更晚的 ID 数值一定更大；停机时长保证 5.0 的第一个时间戳晚于 4.x 发出过的任何时间戳。

::: warning 时钟落后的主机不会被拦下
工具会给新命名空间的每个槽位写入 floor `W`。手工迁移时 5.0 槽位的 floor 为 0：如果某台主机的时钟落后超过停机时长，
它会发出与 4.x 时间范围重叠的 ID，并在机器号相同时重号。租约模式没有可以手工设置的 floor，只能靠停机时长与 NTP 核对。
:::

### 普通号段

1. **停止所有 4.x 实例**。
2. **读出每个号段的 4.x 值 `last_max_id`**。`{ns}` 是 4.x 的 `cosid.namespace`，`{name}` 是号段名，share 号段的名字是 `__share__`：

   | 4.x 后端 | 位置 | 读取 |
   |---|---|---|
   | JDBC | 表 `cosid`，`name = '{ns}.{name}'` | `select last_max_id from cosid where name = 'shop.order';` |
   | Redis | 字符串 `cosid:{ns.name}.adder`（花括号是 key 的一部分） | `GET "cosid:{shop.order}.adder"` |
   | MongoDB | 集合 `cosid`，`_id = '{ns}.{name}'` | `db.cosid.findOne({_id: "shop.order"}).lastMaxId` |
   | ZooKeeper | 节点 `/cosid/{ns}.{name}`，8 字节大端整数 | `zkCli` 不能直接显示，用下面的 `plan` 读取 |

   也可以用只读的 `cosid-migration plan`（操作手册第 2 步）一次读出全部值，报告中每个号段都列出 4.x 的值。
3. **（建议）手工封存**：把 4.x 的值原子地加上一个大数（例如 `2^40` = `1099511627776`），然后取 `last_max_id = 封存后的值 − 2^40`。
   这样封存前的取段都被计入，遗漏的 4.x 实例此后取到的区间也远离 5.0；回滚时，4.x 对每个已封存的 key 从更大的值继续，同样不会重号；
   不封存，或 5.0 在迁移后新建了 key，回滚前都要多做一步（见[回滚](#回滚)）。

   | 4.x 后端 | 封存（返回或读回封存后的值） |
   |---|---|
   | JDBC | 在一个事务中：`update cosid set last_max_id = last_max_id + 1099511627776 where name = 'shop.order';` 然后 `select last_max_id from cosid where name = 'shop.order';` |
   | Redis | `INCRBY "cosid:{shop.order}.adder" 1099511627776` |
   | MongoDB | `db.cosid.findOneAndUpdate({_id: "shop.order"}, {$inc: {lastMaxId: NumberLong("1099511627776")}}, {returnDocument: "after"})` |
   | ZooKeeper | 没有可用的 shell 命令；需要封存时请用工具 |

4. **在 5.0 中给对应的生成器设置 `initial-offset = last_max_id + 1`**（见[生成器配置](../../reference/config/generators.md)）。
   share 号段对应 `default` 生成器。

   ```yaml
   cosid:
     namespace: shop
     generators:
       order:
         strategy: segment
         store: main
         initial-offset: 120001   # 4.x 的 last_max_id 为 120000
   ```

5. **启动 5.0**。

原理：4.x 每次取段都把 `last_max_id` 原子地推进一个 step，所以它是所有实例已预留区间的上界；5.0 的第一个 ID 是 `last_max_id + 1`。

::: warning `initial-offset` 只对新 key 生效
它只在 5.0 的 key 首次创建时使用。必须在 5.0 **第一次启动之前**配置好；如果 5.0 已经用这个 key 发过号（例如提前试运行过），
它不再起作用，请先确认 5.0 存储中没有这个 key。
:::

## 回滚

先停止该命名空间的所有 5.0 实例：回退时 4.x 与 5.0 同样不能同时运行。

- **号段，已封存——仅限既有 key**（`apply` 没有带 `--no-seal-source`，或做过手工封存）：`apply` 只封存运行时 4.x 存储中**已经存在**的 key
  （记录在 `apply-result.json` 中）。这些 key 可以直接让 4.x 沿用：封存把它们各自调高了封存间隔（2^40），只要 5.0 在该 key 上预留的号少于 2^40，
  4.x 就会在 5.0 发出的一切之上继续。**封存不保护 `apply` 之后由 5.0 新建的 key**（见下一条）。
- **迁移后 5.0 新建的号段 key（无论是否封存）**：如果 5.0 在迁移后新开了任何号段 key——例如周期（分组）号段在 5.0 运行期间进入的新的一天、
  新的月份或新年，或者迁移时 4.x 存储中尚不存在的普通号段（如 `--allow-new` 放行的或后来新增的号段）——**不能直接启动 4.x**。
  这些 key 在 4.x 存储中并不存在，因此从未被 `apply` 封存；直接启动 4.x 时，4.x 会按配置的 offset（默认 `0`）自动初始化缺失的计数器，
  并重新发出 5.0 在该周期或该号段里已经发过的 ID。由于 `config` 保留了 4.x 的分组文本格式，重发的字符串 ID 会直接冲突。

  启动 4.x 之前，检查 5.0 存储中该命名空间下所有未在 4.x 封存过的 range key（JDBC/MongoDB 的 `cosid_range`、Redis 的 `cosid:{<ns>/*}`、
  ZooKeeper 的 `/cosid/range/<ns>/…`，见[存储后端](../backends/index.md)），读出其 5.0 的 `next` 值，并在 4.x 存储中把对应的 4.x 计数器初始化为
  **不小于 `next`**（或 `next + sealGap`，例如 `next + 1099511627776`）：

  | 4.x 后端 | 初始化缺失的 4.x 计数器（`<next>` ≥ 5.0 的 `next`，或 `next + sealGap`） |
  |---|---|
  | JDBC | `insert into cosid (name, last_max_id, last_fetch_time) values ('shop.order@20261225', <next>, 0);` |
  | Redis | `SET "cosid:{shop.order@20261225}.adder" <next>` |
  | MongoDB | `db.cosid.insertOne({_id: "shop.order@20261225", lastMaxId: NumberLong("<next>"), lastFetchTime: NumberLong("0")})` |
  | ZooKeeper | 没有可用的 shell 命令：在所有 4.x 与 5.0 实例都停止时，用 ZooKeeper 客户端（Curator `create().creatingParentsIfNeeded().forPath(...)`）创建节点 `/cosid/shop.order@20261225` 并写入 8 字节大端值 |

  key 名按 4.x 的写法：普通号段为 `{ns}.{name}`（share 为 `{ns}.__share__`，使用过 `--rename` 时取 4.x 原名，独立命名空间的号段取其 4.x 命名空间）；
  周期号段为 `{ns}.{name}@{groupKey}`，其中 `{groupKey}` 按 **4.x 的 `group.pattern`** 格式化（例如 `yyyyMMdd` 为 `20261225`，4.x 用 `yyMMdd` 则为 `261225`）。
- **号段，未封存**（`apply --no-seal-source`，或手工迁移时跳过了第 3 步）：**不能直接启动 4.x**。4.x 会从它的 `last_max_id`
  继续取段，而 5.0 已经从 `last_max_id + 1` 起发过号：4.x 会再发一遍这些号。启动 4.x 之前，先把每个已迁移的 4.x 值推进到 5.0 在这个
  key 上预留过的一切之上，例如现在补加一次封存间隔，命令与[手工封存](#普通号段)相同：

  | 4.x 后端 | 调高 4.x 的值 |
  |---|---|
  | JDBC | `update cosid set last_max_id = last_max_id + 1099511627776 where name = 'shop.order';` |
  | Redis | `INCRBY "cosid:{shop.order}.adder" 1099511627776` |
  | MongoDB | `db.cosid.updateOne({_id: "shop.order"}, {$inc: {lastMaxId: NumberLong("1099511627776")}})` |
  | ZooKeeper | 没有可用的 shell 命令：在所有 4.x 与 5.0 实例都停止时，用 ZooKeeper 客户端（Curator `setData`）写入节点 `/cosid/shop.order` 的 8 字节大端值 |

  只要 5.0 在这个 key 上预留的号少于 2^40，加 2^40 就够了；否则把 4.x 的值设为不小于 5.0 预留过的最大值（或 5.0 的 `next`）。每个已迁移的 key 都要做，
  包括 share（`{ns}.__share__`）和已迁移的周期 key；迁移后 5.0 新建的 key 仍须按上一条初始化。
- **时间型 ID**：等最后一个 5.0 ceiling 过去（租约 `ttl` 加 `tolerance`，默认 31s）之后再重新启动 4.x。
- **CosIdGenerator 的 friendly 文本**，且 5.0 使用的时区不是 4.x 写文本所用的时区时（固定偏移，或者用 `--zone` 取了其他服务器的时区）：启动 4.x 之前，把每台 4.x 服务器的
  `cosid.generator.zone-id` 设为 5.0 使用的那一个（YAML 中写 `"+02:00"`，`.properties` 中不加引号）。仍用原时区时，只要该时区当前的偏移更小（多数时区的冬季，相差一小时；更靠西的服务器，相差数小时），
  4.x 就落后于 5.0 写过的文本，会再写一遍。如果保留原时区，就要在上述等待之外再等待这个差值。

## 共享的 CosIdGenerator 命名空间

- **独立命名空间的 CosIdGenerator 先单独迁移一次，再迁移各服务。** 4.x 部署若把 `cosid.generator.namespace` 设成与 `cosid.namespace`
  不同的命名空间，就是在各服务之间共享这个命名空间里 CosIdGenerator 的机器号。5.0 用命名 machine `cosid.machines.generator` 承接：
  1. 单独迁移共享命名空间一次：`plan --namespace <共享命名空间> --layout-config <任一服务的配置>`，再 `apply`。计划默认把 5.0 的槽位放在 CosIdGenerator
     节点空间的顶端（`--slot-offset` 可改），并报告余量：4.x 还能分出多少机器号才会碰到 5.0 的节点号（4.x 默认位宽下约 104 万个）。
     没有机制阻止 4.x 用完余量，所以计划记录 `guaranteed: false`。有偏移时 4.x 可以继续运行，各服务逐个切换；切换期间不要把 4.x 扩容到偏移以上（`verify` 会检查）。
     `--slot-offset 0` 表示一次性切换，共享它的服务都必须停止。
  2. 照常迁移各服务：在第 1 步完成之前，服务的 `apply` 会拒绝执行；`config` 会写出 `cosid.machines.generator`，并给 cosid80 写 `machine: generator`。
  共享该命名空间的所有服务必须使用相同的 `bits`、`tolerance` 与 `slot-offset`。使用 friendly 文本时 `zone` 也必须相同：`config` 按每个服务自己的
  `zone-id` 或 `--zone` 写出，没有任何检查；槽位转到时区靠后的服务时，可能重复 ID。
- **独立命名空间的 snowflake 按同样的方式迁移。** 4.x 的 snowflake 定义若有与 `cosid.namespace` 不同的 `namespace`
  （`cosid.snowflake.provider.<name>.namespace` 或共享 snowflake 的），它的机器号就在那个命名空间按自己的 `machine-bit` 分配，
  常用来让多个服务的号互不重复。5.0 为每个这样的命名空间生成一个命名 machine `cosid.machines.<命名空间>`（字母、数字与 `-` 以外的字符换成 `-`），
  并给 snowflake 写 `machine: <该名字>`。先按上文单独迁移这个命名空间一次，再迁移各服务：`plan --namespace <它> --layout-config <任一服务的配置>`，
  再 `apply`。槽位位数默认等于 snowflake 的 `machine-bit`，没有留出偏移的空间，因此是一次性切换，使用它的 4.x 实例都必须停止
  （`--slot-bits` 取小一些才能用 `--slot-offset`）。在这一步完成之前，各服务的 `apply` 会拒绝执行；`config` 按迁移后的槽位参数写出该 machine。
  （5.0.0-rc.1 的 `config` 会丢掉这个命名空间，共享它的服务会发出相同的号。）

## 多个服务共用的号段计数器

在 4.x 中，写同一张表的多个服务从同一个计数器取号：号段名相同，命名空间也相同，后者由 `cosid.segment.provider.<name>.namespace`
（或 `cosid.segment.share.namespace`）指定，与各服务自己的 `cosid.namespace` 无关。5.0 的号段没有自己的命名空间，key 就是 `{cosid.namespace}/{name}`。
如果随各服务分别迁移，`shared.order` 会变成 `svc-a/order` 与 `svc-b/order` 两个计数器，发出相同的号：分组号段从下一个周期起，普通号段在未封存时立即重号
（封存只是让它们相距 2^40）。存储里看不出谁在从计数器取号，所以 `plan` 会警告，`apply` 与 `config` 会拒绝这类号段，直到你作出决定：

- **没有其他服务从中取号。** 给 `apply` 加上 `--confirm-exclusive <4.x 命名空间>`，每个命名空间一次：它声明没有其他服务
  从本配置放在该命名空间的号段取号。`config` 会从结果文件读到它；如果结果文件来自 5.1.2 之前的工具，也要给 `config` 加上。
  唯一的例外是 `cosid.namespace` 相同、并且用同一份 `apply-result.json` 转换的服务：只执行一次 `plan` 与 `apply`，再为每个服务各执行一次 `config`。
  各自计划可能拆分计数器：4.x 的 share 在一个服务里是 `default`，在同时启用 snowflake share 的服务里是 `segment-share`。
  `plan` 与 `apply` 都要带上含有这些定义的 `--layout-config`：计划没有读到的计数器，无论是否确认，`apply` 都会拒绝；结果中没有的计数器，
  `config` 也会拒绝，除非用 `--allow-new` 放行它的生成器。
- **还有其他服务从中取号。** 把该命名空间单独迁移一次，此后所有号都从这一个 5.0 命名空间取：
  1. 停止所有从中取号的 4.x 服务。
  2. 为共用的命名空间写一份 4.x 配置：`cosid.namespace: shared`、各服务的 `cosid.segment.distributor`，以及任一服务放在该命名空间的全部号段；
     如果其中没有 share，则设置 `cosid.segment.share.enabled: false`。如果 `shared` 正是其中某个服务的 `cosid.namespace`，那就是在它自己的配置中补上缺少的定义。
  3. 执行 `plan --namespace shared --layout-config shared.yaml`、`apply`、`verify` 与 `config --input shared.yaml`：`shared.order` 变为
     `shared/order`，无需任何确认。输出是一份 `cosid.namespace: shared` 的 5.0 配置。
  4. 从各服务的 4.x 配置中去掉这些定义，其余部分照常迁移。share 要用 `cosid.segment.share.enabled: false` 去掉：4.x 默认启用它，只删除配置块不够，
     `config` 会要求一个 `default` 生成器，此时不能用 `--allow-new` 放行它。
  5. 在 5.0 中，从第 3 步的生成器取号，它们都在 `cosid.namespace: shared` 上；多个运行时可以同时使用它，共用同一计数器。可以是 `cosid.namespace` 为
     `shared` 的应用；可以是自己另有生成器的服务，在代码中再启动一个 `CosIdRuntime`（不要注册为 Spring Bean，自动装配只允许一个）；也可以由一个应用统一发号，
     例如 [cosid-server](../server.md#由服务端发号)。

如果 5.0 已经运行才看到 `verify` 的警告，请在其他每个服务的 4.x 配置中查找该命名空间里的同名号段。只要有一个服务有，
两个服务自迁移到 5.0 起就可能已经发出相同的号，除非两者都是用这份结果转换的。5.0.0 至 5.1.1 的工具会不加提示地拆分这样的计数器。

## 静态代码中取号

4.x 代码常在任意位置用 `DefaultIdGeneratorProvider.INSTANCE.getShare().generate()` 取号。5.0 没有全局单例（D17）：每个运行时
都属于启动它的一方。替代做法：

1. **注入生成器。** 名为 `default` 的生成器是主 `IdGenerator` Bean，每个生成器也以自己的名字注册为 Bean
   （`@Qualifier("order") IdGenerator`）。大多数静态调用所在的代码都可以改为接收 Bean。
2. **必须静态调用时**（实体构造器、静态工具类），在应用里自己放一个 holder：上下文启动后赋值，关闭时清空：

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

   上下文启动前或关闭后调用会失败，而不是从已关闭的运行时发号。同一个 JVM 里有两个 Spring 上下文时（测试、父子上下文），
   每个都会给 holder 赋值：每个上下文一个 holder，或者不用 holder。
3. **不用 Spring 时**，调用 `CosIdRuntime.start` 的代码持有运行时（并负责关闭它）：把运行时或其生成器传给使用它们的地方。

## Artifact 与代码

| 4.x | 5.0 |
|---|---|
| 带 Gradle feature variants 的 `cosid-spring-boot-starter` | `cosid-spring-boot-starter` + `cosid-store-<backend>` |
| `cosid-spring-redis`、`cosid-jdbc`、`cosid-mongo`、`cosid-zookeeper` | `cosid-store-redis`、`-jdbc`、`-mongo`、`-zookeeper` |
| proxy 客户端 / proxy 服务端 | `cosid-store-remote` / cosid-server 镜像（仅新 API） |
| `cosid-jackson`、`cosid-mybatis`、`cosid-spring-data-jdbc`、`cosid-activiti`、`cosid-flowable`、`cosid-axon` | 同名 artifact（D29），各自只依赖 `cosid-core` 与自己的三方库 |
| `cosid-jackson` 的 `@AsString` | 属性改名（`value` → `codec`、`radixCharSize` → `width`……，见 [Jackson](../integrations/jackson.md#从-4-x-迁移)）；只支持 Jackson 3，不支持 Jackson 2 |
| `cosid-accessor` | `cosid-core`（`me.ahoo.cosid.accessor`） |
| `cosid-test` | `cosid-store-tck` |
| `cosid-dependencies` | `cosid-bom` |
| `cosid-sharding` | `cosid-sharding`（用 `ShardingRange` 取代 Guava 的 `Range`） |
| Java 17 | **Java 21**，Spring Boot 4.1.2+ |

| 4.x API | 5.0 |
|---|---|
| `SnowflakeId`、`MillisecondSnowflakeId`、`SecondSnowflakeId`、`ClockSync*`、`StringSnowflakeId` | `IdGenerator` bean；`TimeBasedGenerator`、`Layout`、`ClockRegressionPolicy`；文本通过编解码器输出 |
| `SegmentId`、`SegmentChainId`、`DefaultSegmentId` | 带 `BatchPolicy` 的 `SegmentGenerator` |
| 分组号段、`generateGrouped` | `PeriodicSegmentGenerator`、`GroupedId` |
| `CosIdGenerator`（Radix62 / Friendly） | `cosid80` + `PartsCodec` |
| `IdConverter` 系列 | `IdCodec`：`Radix`、`Friendly`、`DatePrefix`、前缀 / 后缀 |
| `SnowflakeIdStateParser` | `Layout.unpack`、`Friendly.decode` |
| `IdGeneratorProvider`、`DefaultIdGeneratorProvider.INSTANCE`、share | `CosIdRuntime`、名为 `default` 的生成器（[静态代码中取号](#静态代码中取号)） |
| `IdGeneratorProvider.set(name, generator)` | `strategy: custom` + `ref: <bean>`（`GeneratorSpec.Custom`），或在 `RuntimeSpecCustomizer` 中用 `GeneratorSpec.Instance` |
| `MachineIdDistributor` 系列、guarder、`~/.cosid-machine-state` | `cosid.machine.leased` / `static`（见[槽位租约](../concepts/slot-lease.md)） |
| `IntegerIdGenerator`、`UncertaintyIdGenerator`、`LazyIdGenerator` | `IdGenerators.toInt`、`.uncertain`、`.lazy` |
| `IdGenerator.generateAsString()`、`idConverter()` | `runtime.stringGenerator(name)`、`runtime.text(name)`、`runtime.get(name, IdCodec.class)`。**默认文本变了**：4.x 默认用 radix 62 转换并补零到 11 位；5.0 不写 codec 的 spec 是十进制。Spring 用户经 `config` 会得到显式的 radix 62 codec；在代码里要保持 4.x 的文本，请写 `codec: [ { radix: { radix: 62, width: 11, pad-start: true } } ]` / `CodecSpec.Radix(62, 11, true)` |
| `me.ahoo.cosid.annotation` 的 `@CosId` | `me.ahoo.cosid.accessor` 的 `@CosId` |
| `CosIdEventListener` | `GeneratorListener`（`RuntimeOptions.listener`） |
| `Stat`、`Statistical` | `CosIdRuntime.describe()`（`GeneratorInfo`） |
| `UuidGenerator`（随机的 UUIDv4） | `IdGenerators.uuid()`；需要按时间有序的 UUID 时用 `strategy: uuidv7`（[生成器](../../reference/config/generators.md#uuidv7)） |
| `CosIdStoreProvider` | `StoreProvider` |
| `Customize*Properties` | `RuntimeSpecCustomizer` |
| Actuator 对生成器的 DELETE | `cosid.generators.<name>.disabled: true` |
| `guarder.fail-fast: false` | 不提供：它以唯一性换取可用性（P1） |
