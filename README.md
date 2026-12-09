# FailGuard

Servers fail. Gameplay continues.

FailGuard is a proprietary project developing active-passive clustering for standard Paper and Velocity.

## Development Roadmap

<!-- roadmap-progress:start -->
**Overall implementation progress** · `███░░░░░░░░░░░░░░░░░` **16.9%**

**14/83** verified requirements · **3** partial · **4** experimental · **4** blocked · **58** not implemented

- **Current development phase** · Integration research and replication foundations
- **Current engineering milestone** · M4–M6, fenced commit coordination and the first connected-client transaction
- **Latest verified test results** · 6 storage tests and 2 packaging tests passed; 3 MariaDB 11.8.6 integration tests passed, including TLS prepare and ambiguous commit readback; 5 Paper JVM fixture runs passed. [GitHub CI](https://github.com/Maticcm/FailGuard/actions/runs/48274364774) passed for the roadmap commit. [Development log](docs/DEVELOPMENT_LOG.md)
- **Known blockers** · No verified connected-client transfer or independent serving fence. Advancement and recipe output expands the protected state boundary.
- **Production readiness** · Research and development. Protected operation is disabled.

[View the complete Development Roadmap](ROADMAP.md)
<!-- roadmap-progress:end -->

See the [implementation plan](docs/IMPLEMENTATION_PLAN.md), [feasibility report](docs/TECHNICAL_FEASIBILITY.md) and [technical roadmap](docs/ROADMAP.md) for engineering details.

## Build

Use JDK 25. On Linux run `./gradlew --no-daemon build`. On Windows run `gradlew.bat --no-daemon build`. The two plugin JARs are generated under `failguard-paper/build/libs` and `failguard-velocity/build/libs`. See [testing](docs/TESTING.md) for what the checks cover.
