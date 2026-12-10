# Development state

- **Milestone** M6, autonomous protected gameplay on stock Paper and Velocity.
- **Latest hosted-verified baseline** `3c109b6`, which passed all seven jobs in [run 48617110810](https://github.com/Maticcm/FailGuard/actions/runs/48617110810), including both altered staged checkpoint controls.
- **Latest locally verified code** The connected backend fixture rejected a fabricated frontend probe and recovered after each one-way cut. The old primary rejected the held release and, when its local channel remained open, closed it itself. All four prior stall controls passed.
- **Active task** Test loss of database authority with a connected client and resolve the first synchronization pull request after review and verification.
- **Parallel work** AGENT-02 owns synchronization and storage development on `agent02/*`. Track shared contracts and verified pull requests in [coordination](COORDINATION.md).
- **Completed in the baseline** Forced standby prepare, fenced SQL commitment, signed proxy closure for replacement ownership, read-only client recovery and interruption tests before durability and during packet delivery. These paths are exercised by pinned fixtures. The two production entry points advertise unavailable protection.
- **Remaining M6 gates** Qualify input and effect boundaries, database outages and wider network partitions, restart during active service, representative performance and the production artifacts. M7 through M13 remain in the [technical roadmap](ROADMAP.md).
- **Verification** The local proxy suite exercised two transfer directions. A fresh proxy JVM denied admission in both live revocation cases. The four committed drain crash cases required stock Velocity to observe transport loss, close the old route and then wait for signed readiness. The client independently verified restored state. The local baseline clean build passed six storage tests and two packaging tests.
- **Performance** Read-only recovery after one-way backend cuts verified in 14.40 s and 14.02 s. Whole-process suspension verified in 14.20 s and 13.96 s. Earlier event-to-commit samples with preloaded credentials took 181 ms and 421 ms. See [benchmarks](BENCHMARKS.md) and the [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md).
- **Pending hosted CI** Whole-process controls are running in [run 48618295635](https://github.com/Maticcm/FailGuard/actions/runs/48618295635). Both one-way cuts are included in the recovery lane for the next run.
- **Next development action** Exercise a database outage on the proxy connection while the primary is alive with a held signed release. Confirm refusal during loss and publish the verified frontend closure only after the database is reachable again.

The [commercial release plan](COMMERCIAL_RELEASE.md) records the current terms and Java 25 tool evidence. The proposed paid distribution is pending clearance. Technical qualification can continue independently.

See the [consistency model](CONSISTENCY_MODEL.md), [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md) and [development log](DEVELOPMENT_LOG.md) for proof boundaries and reproducers. Commercial activation requires the owner's separate authorization.
