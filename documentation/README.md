# CosId Documentation

Source code for the CosId documentation site. This repository contains the documentation for [CosId](https://github.com/Ahoo-Wang/CosId), a universal, flexible, and high-performance distributed ID generator.

## Quick Start

```bash
pnpm install
pnpm run docs:dev
```

## Available Scripts

```sh
pnpm run docs:dev   # Start development server with hot reload
pnpm run docs:build # Build documentation for production
pnpm run docs:preview # Preview production build locally
```

## Documentation Structure

```
docs/
├── .vitepress/              # VitePress configuration, sidebars, redirects
├── public/                  # Static assets (images, logos)
├── en/                      # English documentation (CosId 5.x)
│   ├── index.md             # Home page
│   ├── guide/
│   │   ├── introduction.md
│   │   ├── getting-started.md
│   │   ├── recipes.md
│   │   ├── server.md
│   │   ├── concepts/        # layout-and-codecs, slot-lease, segment, runtime
│   │   ├── backends/        # index, jdbc, redis, mongo, zookeeper, test-suite
│   │   ├── integrations/    # spring-boot-starter, annotation, jackson, mybatis, spring-data-jdbc, activiti, flowable, axon, sharding
│   │   ├── operations/      # production, kubernetes, monitoring, troubleshooting, faq
│   │   └── migration/       # from-4x
│   └── reference/
│       ├── config/          # basic, generators, server
│       ├── performance/     # benchmark
│       ├── showcase/        # who-is-using
│       └── blog/
└── zh/                      # Chinese documentation (page-for-page parity with en/)
    ├── index.md
    ├── guide/
    └── reference/
```

## How to Contribute

Contributions to improve documentation are welcome! Please refer to the main CosId project's [Contributing Guide](https://github.com/Ahoo-Wang/CosId/blob/main/CONTRIBUTING.md) for more details.

## Links

- [CosId Main Repository](https://github.com/Ahoo-Wang/CosId)
- [Online Documentation](https://cosid.ahoo.me/)
- [Gitee Mirror](https://gitee.com/AhooWang/CosId)
