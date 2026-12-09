# Development state

- **Milestone** M6, autonomous protected gameplay on stock Paper and Velocity.
- **Latest hosted-verified baseline** `f831420`, which passed the build, MariaDB and both connected-client lanes in [run 48371892917](https://github.com/Maticcm/FailGuard/actions/runs/48371892917).
- **Latest locally verified code** The established-backend detection increment in this commit. Prior commit `24c5e0b` passed the hosted build, nine MariaDB tests and stock Velocity lane in [run 48379227108](https://github.com/Maticcm/FailGuard/actions/runs/48379227108).
- **Active task** Exercise a one-way partition of the signed durability receipt and prove that the primary keeps its live client's gameplay effects held.
- **Completed in the baseline** Forced standby prepare, fenced SQL commitment, signed proxy closure for replacement ownership, read-only client recovery and interruption tests before durability and during packet delivery. These paths are exercised by pinned fixtures. The two production entry points advertise unavailable protection.
- **Remaining M6 gates** Establish scoped input and effect boundaries, fault detection during stalls and partitions, recovery after proxy restart, representative performance and qualified production artifacts. M7 through M13 remain in the [technical roadmap](ROADMAP.md).
- **Verification** The local proxy suite exercised two transfer directions. A fresh proxy JVM denied admission in both live revocation cases. The four committed drain crash cases required stock Velocity to observe transport loss, close the old route and then wait for signed readiness. The client independently verified restored state. The local baseline clean build passed six storage tests and two packaging tests.
- **Performance** The pinned withdrawal fixture measured 567–630 ms input-to-commit with 40 ms of injected delay each way and 12.47–13.29 s to independently verify read-only recovery. These are individual samples, with live gameplay performance still unqualified.
- **Pending hosted CI** The automated socket-loss and restart-denial suite runs on push. Resolve any Linux runtime differences before promoting evidence.
- **Next development action** Drop only the standby-to-primary replication traffic after the journal force. Require an actual receipt write, observed loss, a primary timeout with a live held client, process kill and refusal of the uncommitted checkpoint.

The [commercial release plan](COMMERCIAL_RELEASE.md) records the current terms and Java 25 tool evidence. The proposed paid distribution is pending clearance. Technical qualification can continue independently.

See the [consistency model](CONSISTENCY_MODEL.md), [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md) and [development log](DEVELOPMENT_LOG.md) for proof boundaries and reproducers. Commercial activation requires the owner's separate authorization.
