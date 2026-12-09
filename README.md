# FailGuard

Servers fail. Gameplay continues.

FailGuard is a proprietary project developing active-passive clustering for standard Paper and Velocity.

## Development Roadmap

<!-- roadmap-progress:start -->
**Overall implementation progress** · `███░░░░░░░░░░░░░░░░░` **16.9%**

**14/83** verified requirements · **6** partial · **6** experimental · **2** blocked · **55** not implemented

- **Current development phase** · Integration research and replication foundations
- **Current engineering milestone** · M6, two-Paper crash recovery and independent serving fence
- **Latest verified test results** · 6 storage tests and 2 packaging tests passed; 4 MariaDB 11.8.6 integration tests passed, including TLS prepare, ambiguous commit readback and fenced journal recovery; 5 native Paper fixture runs and both connected chest transfers passed. [Linux MariaDB and Paper CI](https://github.com/Maticcm/FailGuard/actions/runs/48277548493) passed. Detached progression replay and warmed capture benchmarks passed. Ten two-Paper crash cases passed across both directions, including death after journal force and during an ambiguous SQL result. A delayed-transport committed trial also passed. [Crash fixture](docs/DISTRIBUTED_PAPER_FIXTURE.md) [Development log](docs/DEVELOPMENT_LOG.md)
- **Known blockers** · The two-Paper crash fixture has a process-death fence. Live primary packet drain, route revocation during a partition, and protected writes after reconnect remain open.
- **Production readiness** · Research and development. Protected operation is disabled.

[View the complete Development Roadmap](ROADMAP.md)
<!-- roadmap-progress:end -->

See the [implementation plan](docs/IMPLEMENTATION_PLAN.md), [feasibility report](docs/TECHNICAL_FEASIBILITY.md) and [technical roadmap](docs/ROADMAP.md) for engineering details.

## Build

Use JDK 25. On Linux run `./gradlew --no-daemon build`. On Windows run `gradlew.bat --no-daemon build`. The two plugin JARs are generated under `failguard-paper/build/libs` and `failguard-velocity/build/libs`. See [testing](docs/TESTING.md) for what the checks cover.
