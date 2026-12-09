# FailGuard

Servers fail. Gameplay continues.

FailGuard is a proprietary project developing active-passive clustering for standard Paper and Velocity.

## Development Roadmap

<!-- roadmap-progress:start -->
**Overall implementation progress** · `███░░░░░░░░░░░░░░░░░` **16.9%**

**14/83** verified requirements · **6** partial · **7** experimental · **2** blocked · **54** not implemented

- **Current development phase** · Integration research and replication foundations
- **Current engineering milestone** · M6, two-Paper crash recovery and independent serving fence
- **Latest verified test results** · [Hosted Linux CI](https://github.com/Maticcm/FailGuard/actions/runs/48301396196) passed the build, 4 real MariaDB tests and the then-current 16 connected cases. All 6 local MariaDB tests now pass, including signed closure checks. The local client fixtures also verified late-drain rejection, crashes during and after drain, and two interruption cases before durability in both directions. [Crash fixture](docs/DISTRIBUTED_PAPER_FIXTURE.md) [Development log](docs/DEVELOPMENT_LOG.md)
- **Known blockers** · The fixture can drain and revoke routes under test coordination. Authenticated epoch-bound release and revocation during partitions, broader state coverage and protected writes after reconnect remain open.
- **Production readiness** · Research and development. Protected operation is disabled.

[View the complete Development Roadmap](ROADMAP.md)
<!-- roadmap-progress:end -->

See the [implementation plan](docs/IMPLEMENTATION_PLAN.md), [feasibility report](docs/TECHNICAL_FEASIBILITY.md) and [technical roadmap](docs/ROADMAP.md) for engineering details.

## Build

Use JDK 25. On Linux run `./gradlew --no-daemon build`. On Windows run `gradlew.bat --no-daemon build`. The two plugin JARs are generated under `failguard-paper/build/libs` and `failguard-velocity/build/libs`. See [testing](docs/TESTING.md) for what the checks cover.
