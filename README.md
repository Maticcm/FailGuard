# FailGuard

Servers fail. Gameplay continues.

FailGuard is a proprietary project developing active-passive clustering for standard Paper and Velocity.

## Development Roadmap

<!-- roadmap-progress:start -->
**Overall implementation progress** · `███░░░░░░░░░░░░░░░░░` **15.7%**

**13/83** verified requirements · **4** partial · **4** experimental · **4** blocked · **58** not implemented

- **Current development phase** · Integration research and replication foundations
- **Current engineering milestone** · M4–M6, fenced commit coordination and the first connected-client transaction
- **Latest verified test results** · 6 storage tests and 2 packaging tests passed; 2 ownership tests passed on MariaDB 11.8.6; 5 Paper JVM fixture runs passed. [Development log](docs/DEVELOPMENT_LOG.md)
- **Known blockers** · No verified connected-client transfer or independent serving fence. Advancement and recipe output expands the protected state boundary.
- **Production readiness** · Research and development. Protected operation is disabled.

[View the complete Development Roadmap](ROADMAP.md)
<!-- roadmap-progress:end -->

See the [implementation plan](docs/IMPLEMENTATION_PLAN.md), [feasibility report](docs/TECHNICAL_FEASIBILITY.md) and [technical roadmap](docs/ROADMAP.md) for engineering details.

## Build

Use JDK 25. On Linux run `./gradlew --no-daemon build`. On Windows run `gradlew.bat --no-daemon build`. The two plugin JARs are generated under `failguard-paper/build/libs` and `failguard-velocity/build/libs`. See [testing](docs/TESTING.md) for what the checks cover.
