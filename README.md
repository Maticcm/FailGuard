<img src="failguard-common/src/main/resources/failguard/logo.svg" align="right" width="100" alt="FailGuard interlocking-cube logo">

# FailGuard

Servers fail. Gameplay continues.

FailGuard is a proprietary project developing active-passive clustering for standard Paper and Velocity.

## Development Roadmap

<!-- roadmap-progress:start -->
**Overall implementation progress** · `███░░░░░░░░░░░░░░░░░` **18.1%**

**15/83** verified requirements · **18** partial · **17** experimental · **2** blocked · **31** not implemented

- **Current development phase** · Integration research and replication foundations
- **Current engineering milestone** · M6, two-Paper crash recovery and independent serving fence
- **Latest verified test results** · The installed Velocity release worker passed 12 connected cases on native Windows. Both serial clients observed separately authorized effects while the fixture poll was paused. The exact recovery-member verifier passed all 11 hosted checks. [Development log](docs/DEVELOPMENT_LOG.md) · [Recovery integration](https://github.com/Maticcm/FailGuard/pull/33)
- **Known blockers** · Wider gameplay coverage, live writes after reconnect, broader storage-fault qualification, and cross-host proxy custody remain open.
- **Production readiness** · Research and development. Protected operation is disabled.

[View the complete Development Roadmap](ROADMAP.md)
<!-- roadmap-progress:end -->

See the [implementation plan](docs/IMPLEMENTATION_PLAN.md), [feasibility report](docs/TECHNICAL_FEASIBILITY.md) and [technical roadmap](docs/ROADMAP.md) for engineering details.

## Fetch command

Run `/failguard fetch` or `/fg fetch` in Minecraft chat. Omit the slash at the Paper or Velocity console. The command renders the violet interlocking cubes alongside a read-only runtime report. Type `/fg fe` and press Tab to complete the subcommand. Grant players `failguard.fetch` on the host that handles the command. Paper grants it to operators by default, and both consoles can run it.

The report reads the loaded plugin version, platform role, elapsed time since plugin enablement and the host's current player count. This build has no active production cluster. The report shows that protection and replication are disabled, the database is unconfigured and there are no latency samples or failover history. The startup banner shows the logo, plugin version, runtime role, Java version and online count before announcing that diagnostics are ready.

With both plugins installed, the proxy handles the command when its permission grants access. Use the Paper console to inspect the backend directly. The stock client font keeps the chat artwork aligned without a resource pack. Console colors follow the host terminal's color support.

## Build

Use JDK 25. On Linux run `./gradlew --no-daemon build`. On Windows run `gradlew.bat --no-daemon build`. The two plugin JARs are generated under `failguard-paper/build/libs` and `failguard-velocity/build/libs`. See [testing](docs/TESTING.md) for what the checks cover.
