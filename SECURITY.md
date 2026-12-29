# Security Policy

## Supported versions

| Version | Spring Boot | Supported                         |
|---------|-------------|-----------------------------------|
| 5.x     | 4.2.1+ (5.0.0–5.1.1: 4.1.2+) | Yes, active support on `main` (fixes go to the latest minor) |
| 4.x     | 4.x         | Maintenance: bug and security fixes only on the `4.x` branch |
| 3.x     | 4.x         | Security and critical fixes only, as 3.4.x patch releases from the `3.x` branch |
| 2.x     | 3.x         | Critical fixes only               |
| 1.x     | 2.x         | No                                |

## Reporting a vulnerability

Please **do not** open a public issue, discussion or pull request for a security problem.

Report it privately instead:

- through [GitHub private vulnerability reporting](https://github.com/Ahoo-Wang/CosId/security/advisories/new), or
- by email to ahoowang@qq.com with the subject `[CosId Security]`.

Include the affected version and module, the configuration involved, and steps or code to reproduce.
Areas that are security sensitive in CosId include the `cosid-server` HTTP API and its authentication (and
`cosid-proxy-server` on 4.x), and anything that can make two instances hand out the same ID (machine slot leases,
clock handling, segment range reservation). See
[cosid-server Authentication](https://cosid.ahoo.me/guide/server.html#authentication) for how to run `cosid-server`
safely.

## What happens next

- We acknowledge the report within 7 days.
- We confirm the issue, agree on a fix and a disclosure date with you, and prepare patched releases.
- The fix is published together with a GitHub security advisory that credits you, unless you prefer otherwise.
