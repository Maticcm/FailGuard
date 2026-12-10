# Development state

- **Milestone** M6, autonomous protected gameplay on stock Paper and Velocity.
- **Latest hosted-verified baseline** `29b8f9b`, which passed all four jobs in [run 48519937350](https://github.com/Maticcm/FailGuard/actions/runs/48519937350). It includes shipped fetch and the Paper receipt-loss regression.
- **Latest locally verified code** The simulation-health store passed ten MariaDB tests. All four pre-release proxy decision cases passed at `d1b8303`. Both stock consoles and Paper chat verified fetch at `1e1430c`.
- **Active task** Distinguish an exhausted simulation thread from a functioning process and prove safe autonomous route revocation while the old process remains alive.
- **Completed in the baseline** Forced standby prepare, fenced SQL commitment, signed proxy closure for replacement ownership, read-only client recovery and interruption tests before durability and during packet delivery. These paths are exercised by pinned fixtures. The two production entry points advertise unavailable protection.
- **Remaining M6 gates** Establish scoped input and effect boundaries, fault detection during stalls and partitions, recovery after proxy restart, representative performance and qualified production artifacts. M7 through M13 remain in the [technical roadmap](ROADMAP.md).
- **Verification** The local proxy suite exercised two transfer directions. A fresh proxy JVM denied admission in both live revocation cases. The four committed drain crash cases required stock Velocity to observe transport loss, close the old route and then wait for signed readiness. The client independently verified restored state. The local baseline clean build passed six storage tests and two packaging tests.
- **Performance** Event-to-commit samples with preloaded credentials took 181 ms and 421 ms. The corresponding prior samples took 256 ms and 674 ms. In the delayed proxy suite the buffered and individual-write ranges overlapped. See [benchmarks](BENCHMARKS.md).
- **Pending hosted CI** [Run 48522279028](https://github.com/Maticcm/FailGuard/actions/runs/48522279028) is active for buffered prepare framing at `c476811`.
- **Next development action** Feed completed Paper ticks to the health store through a worker independent of the tick and commit threads. Deliberately stall the main thread with the process and backend channel alive. Require the Velocity watchdog to close the route from that signal and verify committed recovery.

The [commercial release plan](COMMERCIAL_RELEASE.md) records the current terms and Java 25 tool evidence. The proposed paid distribution is pending clearance. Technical qualification can continue independently.

See the [consistency model](CONSISTENCY_MODEL.md), [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md) and [development log](DEVELOPMENT_LOG.md) for proof boundaries and reproducers. Commercial activation requires the owner's separate authorization.
