# Development state

- **Milestone** M6, autonomous protected gameplay on stock Paper and Velocity.
- **Latest hosted-verified baseline** `049c489`, which passed all six jobs in [run 48525088901](https://github.com/Maticcm/FailGuard/actions/runs/48525088901), including the decisions and simulation-stall suite through Velocity.
- **Latest locally verified code** Eleven MariaDB tests passed, including signed proxy boot succession and stale identity rejection.
- **Active task** Prove safe readiness revalidation after the recovery proxy process restarts.
- **Completed in the baseline** Forced standby prepare, fenced SQL commitment, signed proxy closure for replacement ownership, read-only client recovery and interruption tests before durability and during packet delivery. These paths are exercised by pinned fixtures. The two production entry points advertise unavailable protection.
- **Remaining M6 gates** Establish scoped input and effect boundaries, fault detection during stalls and partitions, recovery after proxy restart, representative performance and qualified production artifacts. M7 through M13 remain in the [technical roadmap](ROADMAP.md).
- **Verification** The local proxy suite exercised two transfer directions. A fresh proxy JVM denied admission in both live revocation cases. The four committed drain crash cases required stock Velocity to observe transport loss, close the old route and then wait for signed readiness. The client independently verified restored state. The local baseline clean build passed six storage tests and two packaging tests.
- **Performance** Event-to-commit samples with preloaded credentials took 181 ms and 421 ms. The corresponding prior samples took 256 ms and 674 ms. In the delayed proxy suite the buffered and individual-write ranges overlapped. See [benchmarks](BENCHMARKS.md).
- **Pending hosted CI** Boot succession is queued for hosted verification on push.
- **Next development action** Hold one exclusive file lock on the proxy host, claim the signed successor boot only after custody is acquired and keep the replacement proxy closed until the standby revalidates the staged checkpoint and signs fresh readiness. Prove refusal of a competing live proxy.

The [commercial release plan](COMMERCIAL_RELEASE.md) records the current terms and Java 25 tool evidence. The proposed paid distribution is pending clearance. Technical qualification can continue independently.

See the [consistency model](CONSISTENCY_MODEL.md), [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md) and [development log](DEVELOPMENT_LOG.md) for proof boundaries and reproducers. Commercial activation requires the owner's separate authorization.
