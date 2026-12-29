# 存储 TCK

`cosid-store-tck` 包含每个存储都要通过的契约、一个内存存储与测试工具。可以用它测试自定义的
`StoreProvider`、新的 `JdbcDialect`，或在没有数据库的情况下测试你的应用。

::: code-group

```kotlin [Gradle (Kotlin)]
dependencies {
    testImplementation(platform("me.ahoo.cosid:cosid-bom:__COSID_VERSION__"))
    testImplementation("me.ahoo.cosid:cosid-store-tck")
}
```

```xml [Maven]
<dependency>
    <groupId>me.ahoo.cosid</groupId>
    <artifactId>cosid-store-tck</artifactId>
    <version>__COSID_VERSION__</version>
    <scope>test</scope>
</dependency>
```

:::

```java
class MyRangeStoreTest extends RangeStoreContract {
    @Override
    protected RangeStore newStore() { return new MyStore(...).ranges(); }
}
class MySlotLeaseStoreTest extends SlotLeaseStoreContract {
    @Override
    protected SlotLeaseStore newStore() { return new MyStore(...).slots(); }
}
```

| 方面 | 用例 |
|---|---|
| 区间 | 第一个区间从 `initialOffset` 开始；并发首次创建只有一个胜出；N 个线程 × M 个存储实例永不重叠且严格递增；超过 2^53 的值保持精确；溢出时抛出 `RangeExhaustedException`；已封存的 key 失败并保留其值（`@OptionalCapability`）；同一连接预留不同 key 互不影响（不会读到残留的 `last_insert_id`）；最长可移植 key（255 个 UTF-16 单位、含非 ASCII 字符）与带点号的生成器名彼此独立 |
| 租约基础 | 槽位选择顺序（幂等、preferred、粘性、最小）；`duplicateOwnerKey` 标记；`Exhausted`；`limit` 边界 |
| 安全性 | 被接管后 `floor ≥` 前一持有者最终的 `ceiling`；释放后 `floor ≥ lastIssued`；`ceiling` 与 `next_floor` 单调；同一 key 的另一个 incarnation 绝不会接管；已过期持有者的续约与释放失败；续约是幂等的 |
| 时钟 | `storeNow` 来自存储；同一次写入中 `expiresAt − storeNow == ttl` |
| 并发 | N 个客户端在同一命名空间中获取到互不相同的槽位 |
| 元数据 | 不一致的 `limit` / `tolerance` 与不一致的 `slotOffset` 被拒绝；最长可移植命名空间与 owner key 准确存储 |

模块中还有：

- `InMemoryStore` 通过所有契约；core 与 Spring 的测试使用它，你的测试也可以使用。它没有注册为 `StoreProvider`：
  直接创建它，或者由你自己的 provider 返回它，再通过 `RuntimeOptions.storeProvider(...)` 传入。
- `ManualClock` 在测试中驱动存储时钟（当后端时钟可控时覆盖 `SlotLeaseStoreContract.storeClock()`）。
- 故障注入包装器（`FaultyRangeStore`、`FaultySlotLeaseStore`、`FaultInjector` 以及 `Fault.Delay` /
  `Fault.Fail` / `Fault.LoseResponse`）可以注入延迟、错误以及会被重放的丢失响应。
- `ContractsRan` 读取 JUnit XML 报告，在契约用例被跳过时失败。每个 CosId 后端都在 `check` 中运行它，
  因此缺少数据库的 CI 任务不会悄无声息地通过。

## 检查契约是否真的运行

`ContractsRan` 的参数是 JUnit XML 报告（`TEST-*.xml`）所在的目录，其后可以跟要检查的契约类
（默认是 `RangeStoreContract` 与 `SlotLeaseStoreContract`）。在测试之后、以测试运行时 classpath 运行它。
每个契约都必须有某个继承它的测试类把全部用例报告为通过；标注了 `@OptionalCapability` 的用例可以跳过。
否则它列出缺少的用例，并以状态码 1 退出。

Gradle，与 CosId 各后端的注册方式相同：

```kotlin
val checkContractsRan by tasks.registering(JavaExec::class) {
    group = "verification"
    val reports = layout.buildDirectory.dir("test-results/test")
    dependsOn(tasks.test)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("me.ahoo.cosid.store.tck.ContractsRan")
    argumentProviders.add(CommandLineArgumentProvider { listOf(reports.get().asFile.absolutePath) })
}
tasks.check {
    dependsOn(checkContractsRan)
}
```

Maven，读取 Surefire 的报告，使用 `exec` goal（单独的 JVM，退出码能让构建失败）：

```xml
<plugin>
    <groupId>org.codehaus.mojo</groupId>
    <artifactId>exec-maven-plugin</artifactId>
    <version>3.5.0</version>
    <executions>
        <execution>
            <id>check-contracts-ran</id>
            <phase>verify</phase>
            <goals>
                <goal>exec</goal>
            </goals>
            <configuration>
                <executable>java</executable>
                <classpathScope>test</classpathScope>
                <arguments>
                    <argument>-classpath</argument>
                    <classpath/>
                    <argument>me.ahoo.cosid.store.tck.ContractsRan</argument>
                    <argument>${project.build.directory}/surefire-reports</argument>
                </arguments>
            </configuration>
        </execution>
    </executions>
</plugin>
```
