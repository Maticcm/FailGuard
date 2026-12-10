# Development state

- **Milestone** M6, autonomous protected gameplay on stock Paper and Velocity.
- **Latest hosted-verified baseline** `bf0bfa3`, which passed all six jobs in [run 48615496254](https://github.com/Maticcm/FailGuard/actions/runs/48615496254), including both staged restarts.
- **Latest locally verified code** All four tick-thread and whole-process stalls passed. Both resumed primary JVMs rejected stale drains after their corresponding replacement had verified readiness. The staged restart controls also refused admission for altered player data.
- **Active task** Exercise one-way failures of the actual proxy-to-Paper gameplay socket while Paper can still reach MariaDB and the standby.
- **Parallel work** AGENT-02 owns synchronization and storage development on `agent02/*`. Track shared contracts and verified pull requests in [coordination](COORDINATION.md).
- **Completed in the baseline** Forced standby prepare, fenced SQL commitment, signed proxy closure for replacement ownership, read-only client recovery and interruption tests before durability and during packet delivery. These paths are exercised by pinned fixtures. The two production entry points advertise unavailable protection.
- **Remaining M6 gates** Qualify input and effect boundaries, asymmetric proxy partitions, restart during active service, representative performance and the production artifacts. M7 through M13 remain in the [technical roadmap](ROADMAP.md).
- **Verification** The local proxy suite exercised two transfer directions. A fresh proxy JVM denied admission in both live revocation cases. The four committed drain crash cases required stock Velocity to observe transport loss, close the old route and then wait for signed readiness. The client independently verified restored state. The local baseline clean build passed six storage tests and two packaging tests.
- **Performance** Whole-process suspension to independently verified read-only recovery took 14.20 s and 13.96 s. Earlier event-to-commit samples with preloaded credentials took 181 ms and 421 ms. See [benchmarks](BENCHMARKS.md) and the [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md).
- **Pending hosted CI** Both whole-process tests were added to the Linux recovery lane. The separate restart lane covers intact and altered checkpoint controls.
- **Next development action** Add a bounded non-gameplay round trip over the exact backend socket. Drop each transport direction separately after an acknowledged probe and held release, require actual frontend closure, then verify the committed state through a real client while the old Paper process remains alive.

The [commercial release plan](COMMERCIAL_RELEASE.md) records the current terms and Java 25 tool evidence. The proposed paid distribution is pending clearance. Technical qualification can continue independently.

See the [consistency model](CONSISTENCY_MODEL.md), [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md) and [development log](DEVELOPMENT_LOG.md) for proof boundaries and reproducers. Commercial activation requires the owner's separate authorization.
