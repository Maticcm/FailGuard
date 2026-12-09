# FailGuard

Servers fail. Gameplay continues.

FailGuard is a proprietary project developing active-passive clustering for standard Paper and Velocity.

## Development Roadmap

<!-- roadmap-progress:start -->
**Overall implementation progress** · `███░░░░░░░░░░░░░░░░░` **16.9%**

**14/83** verified requirements · **6** partial · **8** experimental · **2** blocked · **53** not implemented

- **Current development phase** · Integration research and replication foundations
- **Current engineering milestone** · M6, two-Paper crash recovery and independent serving fence
- **Latest verified test results** · [Hosted Linux CI](https://github.com/Maticcm/FailGuard/actions/runs/48371892917) passed all four lanes at `f831420`. Nine local MariaDB tests and all six proxy cases passed, including suppressed admission before signed readiness in both transfer directions. [Crash fixture](docs/DISTRIBUTED_PAPER_FIXTURE.md) [Development log](docs/DEVELOPMENT_LOG.md)
- **Known blockers** · Signed closure and checkpoint readiness now gate replacement and routing in the fixture. Autonomous primary release, failure detection, partition and restart qualification, broader state coverage and protected writes after reconnect remain open.
- **Production readiness** · Research and development. Protected operation is disabled.

[View the complete Development Roadmap](ROADMAP.md)
<!-- roadmap-progress:end -->

See the [implementation plan](docs/IMPLEMENTATION_PLAN.md), [feasibility report](docs/TECHNICAL_FEASIBILITY.md) and [technical roadmap](docs/ROADMAP.md) for engineering details.

## Build

Use JDK 25. On Linux run `./gradlew --no-daemon build`. On Windows run `gradlew.bat --no-daemon build`. The two plugin JARs are generated under `failguard-paper/build/libs` and `failguard-velocity/build/libs`. See [testing](docs/TESTING.md) for what the checks cover.
