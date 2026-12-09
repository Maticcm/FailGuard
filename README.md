# FailGuard

Servers fail. Gameplay continues.

FailGuard is a proprietary project developing active-passive clustering for standard Paper and Velocity.

## Development Roadmap

<!-- roadmap-progress:start -->
**Overall implementation progress** · `███░░░░░░░░░░░░░░░░░` **16.9%**

**14/83** verified requirements · **6** partial · **7** experimental · **2** blocked · **54** not implemented

- **Current development phase** · Integration research and replication foundations
- **Current engineering milestone** · M6, two-Paper crash recovery and independent serving fence
- **Latest verified test results** · The clean build passed 6 storage tests and 2 packaging tests. [Hosted Linux CI](https://github.com/Maticcm/FailGuard/actions/runs/48296832708) passed the build, 4 real MariaDB tests, connected Paper and 10 crash cases. Both live stale-owner controls, both committed-baseline rollback cases and both proxy-fenced reconnects passed locally. [Crash fixture](docs/DISTRIBUTED_PAPER_FIXTURE.md) [Development log](docs/DEVELOPMENT_LOG.md)
- **Known blockers** · The proxy fixture proves forced route closure under test coordination. Authenticated epoch-bound revocation during partitions, live primary packet drain and protected writes after reconnect remain open.
- **Production readiness** · Research and development. Protected operation is disabled.

[View the complete Development Roadmap](ROADMAP.md)
<!-- roadmap-progress:end -->

See the [implementation plan](docs/IMPLEMENTATION_PLAN.md), [feasibility report](docs/TECHNICAL_FEASIBILITY.md) and [technical roadmap](docs/ROADMAP.md) for engineering details.

## Build

Use JDK 25. On Linux run `./gradlew --no-daemon build`. On Windows run `gradlew.bat --no-daemon build`. The two plugin JARs are generated under `failguard-paper/build/libs` and `failguard-velocity/build/libs`. See [testing](docs/TESTING.md) for what the checks cover.
