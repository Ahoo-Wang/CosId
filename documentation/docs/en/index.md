---
layout: home
title: Universal, Flexible, High-Performance Distributed ID Generator

hero:
  name: "CosId"
  text: "Universal, Flexible, High-Performance Distributed ID Generator"
  tagline: "CosId 5: uniqueness that depends on no clock, one runtime for every strategy, one starter"
  image:
    src: /logo.png
    alt: CosId
  actions:
    - theme: brand
      text: Quick Start
      link: /guide/getting-started
    - theme: alt
      text: Introduction
      link: /guide/introduction
    - theme: alt
      text: Migrating from 4.x
      link: /guide/migration/from-4x
    - theme: alt
      text: 4.x docs
      link: https://github.com/Ahoo-Wang/CosId/tree/4.x/documentation/docs/en
    - theme: alt
      text: GitHub
      link: https://github.com/Ahoo-Wang/CosId

features:
- title: Unique by construction
  icon: 🛡️
  details: "A machine slot is leased as a time window (floor, ceiling]: successive holders satisfy next floor >= previous ceiling inside the store. Clock skew, GC pauses and failovers cost availability, never uniqueness."
- title: Every strategy
  icon: 🌐
  details: "Snowflake (any Layout, milliseconds or seconds, JS-safe), the 80-bit CosId, coordination-free RFC 9562 UUIDv7, segments sized adaptively to a time budget, and periodic segments per year, month or day."
- title: One runtime
  icon: 🧩
  details: "Spring Boot, cosid-server and plain Java all start the same CosIdRuntime from one RuntimeSpec model; stores and named machines are declared once and mixed freely."
- title: Five stores, one contract
  icon: 🗄️
  details: "JDBC (MySQL, MariaDB, PostgreSQL, SQL Server, H2), Redis, MongoDB, ZooKeeper and the remote server implement two primitives, verified by one TCK."
- title: High performance
  icon: 🚀
  details: "No lock and no I/O on the hot path: a segment id is one lock-free atomic increment, a Snowflake id a short critical section with all waits off-lock. 5.0 is gated on matching 4.x in every benchmark."
- title: Observable
  icon: 📈
  details: "19 Micrometer meters, a health indicator covering every started machine lease, and an Actuator endpoint that describes and exercises every generator."
---

::: tip CosId 5
CosId 5 is generally available. The Java API, the `cosid.*` configuration and the storage formats and protocols are
stable: later 5.x releases only add to them. Coming from 4.x? See [the migration guide](/guide/migration/from-4x) and
the offline `cosid-migration` tool; 4.x stays in maintenance
([4.x docs](https://github.com/Ahoo-Wang/CosId/tree/4.x/documentation/docs/en)).
:::
