---
layout: home
title: 通用、灵活、高性能的分布式 ID 生成器

hero:
  name: "CosId"
  text: "通用、灵活、高性能的分布式 ID 生成器"
  tagline: "CosId 5：唯一性不依赖任何时钟，一个运行时承载所有策略，只有一个 starter"
  image:
    src: /logo.png
    alt: CosId
  actions:
    - theme: brand
      text: 快速开始
      link: /zh/guide/getting-started
    - theme: alt
      text: 简介
      link: /zh/guide/introduction
    - theme: alt
      text: 从 4.x 迁移
      link: /zh/guide/migration/from-4x
    - theme: alt
      text: 4.x 文档
      link: https://github.com/Ahoo-Wang/CosId/tree/4.x/documentation/docs/zh
    - theme: alt
      text: GitHub
      link: https://github.com/Ahoo-Wang/CosId

features:
- title: 构造即唯一
  icon: 🛡️
  details: "机器号槽位以时间窗口 (floor, ceiling] 的形式租用：相继持有者在存储内部满足 next floor >= previous ceiling。时钟偏差、GC 停顿与故障切换只影响可用性，绝不影响唯一性。"
- title: 全部策略
  icon: 🌐
  details: "Snowflake（任意 Layout，毫秒或秒，JS 安全）、80 位 CosId、免协调 RFC 9562 UUIDv7、按时间预算自适应调整步长的号段，以及按年、月、日分期的周期号段。"
- title: 一个运行时
  icon: 🧩
  details: "Spring Boot、cosid-server 与纯 Java 都从同一套 RuntimeSpec 模型启动同一个 CosIdRuntime；存储与命名 machine 只声明一次，可自由混用。"
- title: 五种存储，一份契约
  icon: 🗄️
  details: "JDBC（MySQL、MariaDB、PostgreSQL、SQL Server、H2）、Redis、MongoDB、ZooKeeper 与远程服务实现同样的两个原语，由同一套 TCK 验证。"
- title: 高性能
  icon: 🚀
  details: "热路径上没有锁、没有 I/O：号段 ID 是一次无锁原子自增，Snowflake ID 是一个所有等待均在锁外的短临界区。5.0 以每项基准都不低于 4.x 作为发布门槛。"
- title: 可观测
  icon: 📈
  details: "19 个 Micrometer 指标、覆盖每个已启动 machine 租约的健康检查，以及一个可描述并试用每个生成器的 Actuator 端点。"
---

::: tip CosId 5
CosId 5 已正式发布。Java API、`cosid.*` 配置以及存储格式与协议保持稳定，之后的 5.x 只做向后兼容的增量。从 4.x 升级？请看[迁移指南](/zh/guide/migration/from-4x)与离线迁移工具 `cosid-migration`；4.x 进入维护期（[4.x 文档](https://github.com/Ahoo-Wang/CosId/tree/4.x/documentation/docs/zh)）。
:::
