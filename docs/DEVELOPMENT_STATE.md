# Development state

- **Milestone** M6, autonomous protected gameplay on stock Paper and Velocity.
- **Latest hosted-verified baseline** `5cf3e77`, which passed the build, MariaDB and both connected-client lanes in [run 48381476799](https://github.com/Maticcm/FailGuard/actions/runs/48381476799).
- **Latest locally verified code** The instrumented live withdrawal passed with zero and 40 ms injected delay per direction. The corrected receipt fixture at `f6a8cee` held 77 and 92 outbound objects and passed both directions. Both stock consoles and Paper chat verified fetch at `1e1430c`.
- **Active task** Load fixed fixture credentials before opening admission, then verify the same authenticated commit and recovery path.
- **Completed in the baseline** Forced standby prepare, fenced SQL commitment, signed proxy closure for replacement ownership, read-only client recovery and interruption tests before durability and during packet delivery. These paths are exercised by pinned fixtures. The two production entry points advertise unavailable protection.
- **Remaining M6 gates** Establish scoped input and effect boundaries, fault detection during stalls and partitions, recovery after proxy restart, representative performance and qualified production artifacts. M7 through M13 remain in the [technical roadmap](ROADMAP.md).
- **Verification** The local proxy suite exercised two transfer directions. A fresh proxy JVM denied admission in both live revocation cases. The four committed drain crash cases required stock Velocity to observe transport loss, close the old route and then wait for signed readiness. The client independently verified restored state. The local baseline clean build passed six storage tests and two packaging tests.
- **Performance** The [live phase samples](BENCHMARKS.md) measured 256 ms and 674 ms event-to-commit. Cold capture took 22.87–31.59 ms with about 2.4 MB of tick-thread allocations. Loading pinned credential material took 101–154 ms. Steady-state performance remains unqualified.
- **Pending hosted CI** [Run 48519937350](https://github.com/Maticcm/FailGuard/actions/runs/48519937350) was active at `29b8f9b`. Branch CI is configured to let active runs finish while replacing superseded pending runs.
- **Next development action** Prepare the SSL context and standby verifier on the bootstrap worker before readiness. Reuse those pinned credentials on the transaction worker. Re-run zero and 40 ms per-direction trials, then inspect transport framing and use the signed-release proxy suite to verify the complete path.

The [commercial release plan](COMMERCIAL_RELEASE.md) records the current terms and Java 25 tool evidence. The proposed paid distribution is pending clearance. Technical qualification can continue independently.

See the [consistency model](CONSISTENCY_MODEL.md), [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md) and [development log](DEVELOPMENT_LOG.md) for proof boundaries and reproducers. Commercial activation requires the owner's separate authorization.
