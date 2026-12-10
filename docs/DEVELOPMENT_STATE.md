# Development state

- **Milestone** M6, autonomous protected gameplay on stock Paper and Velocity.
- **Latest hosted-verified baseline** `5cf3e77`, which passed the build, MariaDB and both connected-client lanes in [run 48381476799](https://github.com/Maticcm/FailGuard/actions/runs/48381476799).
- **Latest locally verified code** Buffered prepare frames passed nine real MariaDB tests, three delayed withdrawal proxy cases and the receipt-loss and truncated-request controls. The corrected receipt fixture at `f6a8cee` passed both directions. Both stock consoles and Paper chat verified fetch at `1e1430c`.
- **Active task** Verify the committed checkpoint selection through stock Velocity when the primary dies after prepare or during an ambiguous SQL result.
- **Completed in the baseline** Forced standby prepare, fenced SQL commitment, signed proxy closure for replacement ownership, read-only client recovery and interruption tests before durability and during packet delivery. These paths are exercised by pinned fixtures. The two production entry points advertise unavailable protection.
- **Remaining M6 gates** Establish scoped input and effect boundaries, fault detection during stalls and partitions, recovery after proxy restart, representative performance and qualified production artifacts. M7 through M13 remain in the [technical roadmap](ROADMAP.md).
- **Verification** The local proxy suite exercised two transfer directions. A fresh proxy JVM denied admission in both live revocation cases. The four committed drain crash cases required stock Velocity to observe transport loss, close the old route and then wait for signed readiness. The client independently verified restored state. The local baseline clean build passed six storage tests and two packaging tests.
- **Performance** Event-to-commit samples with preloaded credentials took 181 ms and 421 ms. The corresponding prior samples took 256 ms and 674 ms. In the delayed proxy suite the buffered and individual-write ranges overlapped. See [benchmarks](BENCHMARKS.md).
- **Pending hosted CI** [Run 48519937350](https://github.com/Maticcm/FailGuard/actions/runs/48519937350) stayed active at `29b8f9b` while [run 48520246632](https://github.com/Maticcm/FailGuard/actions/runs/48520246632) waited. The new push can supersede the waiting revision.
- **Next development action** Run both pre-release decision branches through the stock proxy. First kill after a later transfer's forced prepare and replay the starting committed checkpoint. Then kill with a real SQL COMMIT reply withheld and recover the newly committed transfer. Require autonomous socket-loss closure and independently verify the expected outcome through Velocity.

The [commercial release plan](COMMERCIAL_RELEASE.md) records the current terms and Java 25 tool evidence. The proposed paid distribution is pending clearance. Technical qualification can continue independently.

See the [consistency model](CONSISTENCY_MODEL.md), [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md) and [development log](DEVELOPMENT_LOG.md) for proof boundaries and reproducers. Commercial activation requires the owner's separate authorization.
