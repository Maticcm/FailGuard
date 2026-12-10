# Development state

- **Milestone** M6, autonomous protected gameplay on stock Paper and Velocity.
- **Latest hosted-verified baseline** `0301668`, which passed all six jobs in [run 48613647658](https://github.com/Maticcm/FailGuard/actions/runs/48613647658), including the eleven MariaDB tests and prior connected crash, decision and simulation-stall cases.
- **Latest locally verified code** Both same-host proxy-restart cases passed. A competing proxy was refused, fresh state verification authorized read-only admission and two negative controls refused admission for altered staged player data.
- **Active task** Detect a fully suspended primary JVM independently of backend socket closure.
- **Parallel work** AGENT-02 owns synchronization and storage development on `agent02/*`. Track shared contracts and verified pull requests in [coordination](COORDINATION.md).
- **Completed in the baseline** Forced standby prepare, fenced SQL commitment, signed proxy closure for replacement ownership, read-only client recovery and interruption tests before durability and during packet delivery. These paths are exercised by pinned fixtures. The two production entry points advertise unavailable protection.
- **Remaining M6 gates** Qualify input and effect boundaries, whole-process stalls and proxy partitions, restart during active service, representative performance and the production artifacts. M7 through M13 remain in the [technical roadmap](ROADMAP.md).
- **Verification** The local proxy suite exercised two transfer directions. A fresh proxy JVM denied admission in both live revocation cases. The four committed drain crash cases required stock Velocity to observe transport loss, close the old route and then wait for signed readiness. The client independently verified restored state. The local baseline clean build passed six storage tests and two packaging tests.
- **Performance** Event-to-commit samples with preloaded credentials took 181 ms and 421 ms. The corresponding prior samples took 256 ms and 674 ms. In the delayed proxy suite the buffered and individual-write ranges overlapped. Same-host restart after staging took 7.36 s and 7.29 s to independently verify the read-only view. See [benchmarks](BENCHMARKS.md) and the [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md).
- **Pending hosted CI** The first restart run is in progress. The new restart lane includes both intact and altered checkpoint controls.
- **Next development action** Suspend the primary after it verifies a signed release. Require Velocity to revoke the still-connected route based on stale process and simulation samples. Recover, resume the old JVM and verify it rejects the old release.

The [commercial release plan](COMMERCIAL_RELEASE.md) records the current terms and Java 25 tool evidence. The proposed paid distribution is pending clearance. Technical qualification can continue independently.

See the [consistency model](CONSISTENCY_MODEL.md), [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md) and [development log](DEVELOPMENT_LOG.md) for proof boundaries and reproducers. Commercial activation requires the owner's separate authorization.
