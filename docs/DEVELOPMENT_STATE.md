# Development state

- **Milestone** M6, autonomous protected gameplay on stock Paper and Velocity.
- **Latest hosted-verified baseline** `f831420`, which passed the build, MariaDB and both connected-client lanes in [run 48371892917](https://github.com/Maticcm/FailGuard/actions/runs/48371892917).
- **Active task** Connect the implemented checkpoint-bound readiness proof to Paper's recovery verifier and replace Velocity's standby routing marker with proof verification.
- **Completed in the baseline** Forced standby prepare, fenced SQL commitment, signed proxy closure for replacement ownership, read-only client recovery and interruption tests before durability and during packet delivery. These paths are exercised by pinned fixtures. The two production entry points advertise unavailable protection.
- **Remaining M6 gates** Autonomous packet-release authorization, failure detection, recovery across asymmetric partitions and proxy restart, representative performance and qualified production artifacts. M7 through M13 remain in the [technical roadmap](ROADMAP.md).
- **Verification** The database increments passed nine MariaDB 11.8.6 tests. The readiness and release cases include missing or altered proof, expiry, an ambiguous SQL reply and route closure. The baseline Linux jobs used Paper 26.3 build 273 and Velocity 4.3.1 build 45. The local baseline clean build passed six storage tests and two packaging tests.
- **Performance** The pinned withdrawal fixture measured 567–630 ms input-to-commit with 40 ms of injected delay each way and 12.47–13.29 s to independently verify read-only recovery. These are individual samples, with live gameplay performance still unqualified.
- **Pending hosted CI** [Run 48375194745](https://github.com/Maticcm/FailGuard/actions/runs/48375194745) passed its build and MariaDB jobs at `c379c54`. Both connected suites were still running when last inspected.
- **Next development action** Verify native player files and chest staging before signing, consume the proof in Velocity, and run a real reconnect plus a test that pauses before publication and verifies refused routing.

The [commercial release plan](COMMERCIAL_RELEASE.md) records the current terms and Java 25 tool evidence. The proposed paid distribution is pending clearance. Technical qualification can continue independently.

See the [consistency model](CONSISTENCY_MODEL.md), [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md) and [development log](DEVELOPMENT_LOG.md) for proof boundaries and reproducers. Commercial activation requires the owner's separate authorization.
