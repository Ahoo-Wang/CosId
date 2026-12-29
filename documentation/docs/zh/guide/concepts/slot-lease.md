# 机器号槽位租约

时间型 ID 将 `(time, slot, sequence)` 打包在一起。只要两个实例从不在**同一槽位上发出相同的时间戳**，它们就绝不会冲突。4.x 试图通过给每个实例分配一个槽位（"机器号"）来近似保证这一点，从而不得不依赖各主机时钟接近、所有实例配置相同的 safe-guard 时长，以及本地水位线及时写盘。CosId 5 去掉了所有这些假设。

## 第一性原理：窗口不变式 W

在 CosId 5 中，租约不仅仅是槽位的所有权，而是**在一个槽位上某个时间窗口 `(floor, ceiling]` 内发号的独占权**：

```
持有者规则：发出时间戳 t（覆盖 [t_ms, t_ms + unit - 1]）当且仅当
            floor < t_ms  且  t_ms + unit - 1 <= ceiling

存储规则：  同一槽位上相继的第 k 任与第 k+1 任持有者满足
            floor_(k+1) >= ceiling_k          （正常释放时 >= max(floor_k, min(lastIssued_k, ceiling_k))）
```

这就是**窗口不变式 W**（D22）。存储通过每次状态变更一次原子 compare-and-set 维护 `next floor >= previous ceiling`，每个生成器在临界区内发布每个 ID 之前都会检查 `(floor, ceiling]`。由于同一槽位上相继的窗口严格不相交，而同一任期内的序列器严格单调，**唯一性不依赖任何时钟准确、不依赖 GC 停顿短暂，也不依赖网络快速**。时钟只决定租约*何时*过期、他人何时可以取得该槽位——那是可用性，绝非安全性。

```mermaid
sequenceDiagram
    participant A as 持有者 A (incarnation 1)
    participant S as SlotLeaseStore (槽位 3)
    participant B as 持有者 B (incarnation 2)

    A->>S: acquire(slot 3, ttl=30s, tol=1s)
    S-->>A: fence=1, window=(0, 31s], next_floor=31s
    Note over A: 仅在 (0, 31s] 内发号
    A->>S: 在 ttl/3 处 renew(fence=1)
    S-->>A: fence=1, window=(0, 41s], next_floor=41s
    Note over A: GC 停顿或崩溃越过 41s（拒绝任何 t > 41s）
    B->>S: expiresAt 之后 acquire(slot 3)
    S-->>B: fence=2, window=(41s, 72s], next_floor=72s
    Note over B: 等待 t > 41s 后在 (41s, 72s] 内发号
```

| 发生的情况 | 影响 | 唯一性 |
|---|---|---|
| 主机时钟比存储快出超过 `tolerance` | 生成器提前触达 `ceiling`，最多等待 `regression.waitUpTo` 等续约（超时抛 `SlotWindowExceededException`） | 保持 |
| 主机时钟比存储慢 | 新持有者等待越过 `floor` 的时间变长 | 保持 |
| 存储时钟跳变（故障切换、NTP） | 租约提前或推迟过期 | 保持：`floor` 与 `ceiling` 只增不减 |
| 进程冻结超过过期时间（GC 停顿、虚拟机挂起） | 恢复后其时间戳超出 `ceiling`，拒绝发号 | 保持 |

## 租约模型

```java
public final class SlotLease {       // 通过 SlotLease.builder() 构造；toBuilder() 派生副本
    String namespace();
    int slot();
    Owner owner();
    long fence();                    // acquire、接管、release 时 +1；renew 不变
    long expiresAt();                // 存储时钟，毫秒：他人何时可以取得该槽位
    long floor();                    // 毫秒，不含：发出的时间戳必须满足 t > floor
    long ceiling();                  // 毫秒，含：发出的时间戳必须满足 t + unit - 1 <= ceiling
    long storeNow();                 // 产生本租约那次写入时的存储时钟
    public static Builder builder();
    public Builder toBuilder();
}

public record Owner(String key, UUID incarnation) {}

public sealed interface AcquireResult {
    final class Acquired implements AcquireResult {
        SlotLease lease();
        AcquireReason reason();      // IDEMPOTENT、PREFERRED、STICKY、LOWEST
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

- `ceiling = expiresAt + tolerance`。`tolerance`（默认 `1s`，D20）是持有者在存储过期时间之后仍可发号的余量。它只权衡可用性：较大的 `tolerance` 能容忍更大的时钟偏差，同时崩溃持有者的槽位也会空闲更久。
- **所有者 key** 是逻辑身份（默认为 `host:port` 或 `host:pid`，也可通过 `owner-key` 配置）。**incarnation** 是每个 `LeaseKeeper` 启动时生成的全新 UUID（即使在同一个 JVM 内，同一命名空间也不重复）。同一 key 但不同 incarnation 的存活租约**绝不**被接管：新进程会取得另一个槽位并触发 `onDuplicateOwnerKey`。4.x 会直接收回槽位，可能导致长达一分钟的重复发号。

### 选槽

每次尝试都是对单个槽位的一次原子条件更新；顺序只是尽力而为的偏好：

1. 该 `(key, incarnation)` 已持有的槽位：幂等重试（fence 不变）；
2. `preferred-slot`（若空闲或已过期），例如 StatefulSet Pod 序号；
3. 上一任所有者 key 相同的空闲或过期槽位（"粘性"，取代 4.x 永不过期的 *stable* 租约）；
4. `2^bits` 以下编号最小的空闲或过期槽位；
5. 全部被占用：`Exhausted(earliestExpiresAt)`。

### 存储端状态变更

| 操作 | CAS 条件 | 状态更新 |
|---|---|---|
| `acquire` | 槽位空闲（`owner == null`）或已过期（`expiresAt < now`） | `fence + 1`；`floor = next_floor`；`expiresAt = now + ttl`；`ceiling = max(expiresAt + tolerance, floor)`；`next_floor = ceiling` |
| `renew` | `owner.incarnation` 与 `fence` 均匹配 | `expiresAt = max(expiresAt, now + ttl)`；`ceiling = max(ceiling, expiresAt + tolerance)`；`next_floor = ceiling`；`fence` 不变（重放续约仍幂等成功） |
| `release` | `owner.incarnation` 与 `fence` 均匹配 | `owner = null`；`expiresAt = now`；`next_floor = max(floor, min(lastIssued, ceiling))`；`fence + 1` |

正常释放会把精确的 `lastIssued` 写入 `next_floor` 并清空 `owner`，因此下一任持有者可以立刻接手槽位，并紧接最后发出的毫秒开始发号。

## LeaseKeeper

每个**已启动的租用 machine**（默认 machine 以及每个被引用的[命名 machine](#命名-machine)）都运行一个独立的 `LeaseKeeper`（D18、D37），各自持有独立的 incarnation。选择该 machine 的所有时间型生成器共享它的 `SlotHandle`，每次发号通过一次 volatile 读取得当前的 `SlotBinding`。

- 续约每 `ttl/3` 在异步执行器（默认为运行时的虚拟线程执行器）上执行，按单调经过时间调度，因此墙钟跳变不会推迟续约。续约失败按指数退避重试（`100ms` 起，上限 `ttl/6`）；在到达 `ceiling` 之前生成器照常发号。
- 若续约延迟导致生成器触及 `ceiling`，生成器会在锁外最多等待 `regression.waitUpTo`（触发 `onWindowExceeded`），超时则抛出 `SlotWindowExceededException`。
- 若续约发现租约已丢失（返回空），旧的 `SlotBinding` 会立即失效（生成器以 `SlotLostException` 快速失败），随后 `LeaseKeeper` 重新获取一个新槽位、新窗口以及递增的 `generation`。
- 启动时遇到槽位耗尽会在 `acquire-timeout`（默认 `ttl`；`0` 表示只尝试一次，D42）内重试，超时则启动失败。运行期间重新获取会持续重试，期间生成器快速失败。
- 每次 acquire/renew 调用都会在调用中点将 `storeNow` 与本地时钟比较。偏差超过 `tolerance/2` 时触发 `onClockSkew`（仅用于观测，绝非安全检查）。
- **不提供租约丢失后继续发号的开关**（P1）：在任何分布式模型下这都可能产生重复 ID。

关闭严格有序：每个生成器先进入终止状态并报告精确的 `lastIssuedMillis()`，然后每个 machine 以选择自己的那些生成器的最大 `lastIssued` 释放租约（命名 machine 按启动逆序，最后是默认 machine），最后关闭存储与运行时自建的执行器。

## 默认值

| 设置 | 默认值 | 说明 |
|---|---|---|
| `ttl` | `30s` | 崩溃实例的槽位最多 `30s`（+ `tolerance`）后可被重用 |
| 续约间隔 | `ttl/3` | 按单调经过时间调度 |
| `tolerance` | `1s` | 命名空间级（D20）：命名空间记录 `{limit, tolerance, slotOffset}`，参数不一致会抛出 `NamespaceMismatchException` |
| `bits` | `10` | `1024` 个槽位；必须满足 `slot-offset + 2^bits <= 2^node-bits` |
| `acquire-timeout` | `ttl` | 启动时等待空闲槽位的上限；`0` 表示只试一次（D42） |
| `slot-offset` | `0` | 见[槽位偏移](#槽位偏移) |

## 静态槽位

当部署本身已保证槽位唯一（每台主机固定编号或 StatefulSet 序号）时，`machine.static`（`StaticSlot`）跳过存储，改由本地文件提供时间窗口：

```yaml
cosid:
  machine:
    static:
      slot: ${POD_ORDINAL}
      state-file: /var/lib/cosid/state   # 在重启之间持久化 ceiling
      ahead: 10s
```

- 发出第一个 ID 之前，`StaticSlot` 将 `ceiling = max(floor, now + ahead)`（`ahead` 最小为 `2ms`，默认 `10s`）写入 `state-file` 并 fsync。剩余不足 `ahead/2` 时，后台任务先落盘并 fsync 下一个 ceiling，再提高内存中的上限。
- 重启时 `floor = max(文件中的 ceiling, not-before)`：崩溃后再发生时钟回跳也不会重复发号。正常关闭时，`close(lastIssued)` 写入 `max(floor, min(lastIssued, ceiling))`，使下次启动紧接最后发出的时间戳开始。
- **没有 `state-file` 时，无法防范跨重启的时钟回拨。** 生产环境请务必挂载持久化 `state-file`。同一运行时内的两个静态 machine 不能共用同一个 `state-file`。
- `not-before` 提供 `state-file` 尚不存在时的 floor；迁移工具会写入它（见[迁移指南](../migration/from-4x.md)中的 W）。

## 命名 machine

一个运行时有一个默认 machine（`cosid.machine`）和任意多个命名 machine（`cosid.machines.<name>`，代码中为 `RuntimeSpec.Builder.machine(name, spec)`，D37）。每个 machine 在各自的命名空间里持有一个槽位；时间型生成器通过 `machine: <name>` 选择它。规则：

- 所有已启动 machine 的命名空间必须两两不同；名字 `default` 保留给 `cosid.machine`。
- 只有被至少一个已启用时间型生成器选中的 machine 才会启动，也只打开它们依赖的存储。
- 各 machine 按确定顺序依次启动（先默认 machine，再按名字排序的命名 machine），并按逆序释放，各自报告属于自己的生成器的最大 `lastIssued`。
- 指标携带 `machine` 标签（`default` 或命名 machine 的名字），健康检查详情逐个列出每个已启动的 machine（见[监控](../operations/monitoring.md)）。

### 槽位偏移

`leased.slot-offset`（默认 `0`）平移写入 ID 的节点号：**节点号 = slot-offset + slot**。存储内部仍管理 `[0, 2^bits)` 的槽位，仅编码进 ID 的节点号发生平移。该 machine 上的每个生成器都必须满足 `slot-offset + 2^bits <= 2^node-bits`。命名空间元数据记录 `{limit, tolerance, slotOffset}`（缺少 `slotOffset` 的旧元数据按 `0` 读取），取值不同的运行时启动时会抛出 `NamespaceMismatchException`。

偏移保留了下方较低的节点号，从而在[滚动迁移](../migration/from-4x.md)期间让 4.x 实例（机器号低于偏移）与 5.0 实例可以并发发号。偏移在命名空间中一经使用，切勿修改。

## 跨服务全局唯一

单个服务的 ID 通过自己的命名空间隔离。如果需要**跨服务**全局唯一的 ID（例如 `cosid80` 令牌，或多个服务写入同一张表的 ID），请为这些服务配置一个位于共享命名空间的命名 machine：

```yaml
# 共享全局 ID 的每个服务配置完全一致
cosid:
  namespace: ${spring.application.name}   # 默认 machine 与号段仍按服务隔离
  stores:
    cache: { type: redis, options: { uri: "redis://redis:6379" } }
  machine:
    leased: { store: cache }
  machines:
    global:
      namespace: global-ids
      leased: { store: cache, bits: 12 }   # 4096 个槽位：所有服务合计的 Pod 峰值，含滚动发布的 surge
  generators:
    token: { strategy: cosid80, machine: global }
```

- 共享 `global-ids` 的每个服务必须配置相同的存储、`bits`、`tolerance` 与 `slot-offset`；首个启动的实例将它们写入命名空间元数据，参数不一致的后续实例会启动失败。
- 使用 `friendly` 文本时，每个服务还必须配置**完全相同的固定偏移量 `zone`**。跨服务之间没有自动检查，槽位迁移到时区靠后的实例时可能导致文本 ID 重复（[原因](layout-and-codecs.md#friendly-文本与夏令时)）。
- 按所有参与服务合计的 Pod 峰值（含滚动发布 surge）规划 `bits`（`cosid80` 拥有 20 位节点号，余量充裕）。
- 受限的 `cosid-server` Bearer 令牌必须同时放行服务自身命名空间与共享命名空间。
- 非 JVM 客户端或发号量极低的服务可以直接调用 `cosid-server` 的 `/ids` 端点，而不必自行持有槽位租约（见 [cosid-server](../server.md)）。
