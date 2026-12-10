# Development state

- **Milestone** M6, autonomous protected gameplay on stock Paper and Velocity.
- **Latest hosted-verified baseline** `7ad0b16`, which passed all seven jobs in [run 48620897874](https://github.com/Maticcm/FailGuard/actions/runs/48620897874), including both one-way backend cuts and reserved-channel negative controls.
- **Latest locally verified code** Fourteen MariaDB tests passed with V008. The standalone proofs cover signed successor custody, stale boots, exact committed head, pending-replay abort and lost closure replies. The existing staged restart passed withdrawal with V008.
- **Active task** Bind an active-route proxy restart to a signed successor closure for the exact old owner and committed head. Review AGENT-02 pull requests as updates arrive.
- **Parallel work** AGENT-02 owns synchronization and storage development on `agent02/*`. Track shared contracts and verified pull requests in [coordination](COORDINATION.md).
- **Completed in the baseline** Forced standby prepare, fenced SQL commitment, signed proxy closure for replacement ownership, read-only client recovery and interruption tests before durability and during packet delivery. These paths are exercised by pinned fixtures. The two production entry points advertise unavailable protection.
- **Remaining M6 gates** Qualify input and effect boundaries, database outages and wider network partitions, restart during active service, representative performance and the production artifacts. M7 through M13 remain in the [technical roadmap](ROADMAP.md).
- **Verification** The local proxy suite exercised two transfer directions. A fresh proxy JVM denied admission in both live revocation cases. The four committed drain crash cases required stock Velocity to observe transport loss, close the old route and then wait for signed readiness. The client independently verified restored state. The local baseline clean build passed six storage tests and two packaging tests.
- **Performance** Read-only recovery after one-way backend cuts verified in 14.40 s and 14.02 s. Whole-process suspension verified in 14.20 s and 13.96 s. Earlier event-to-commit samples with preloaded credentials took 181 ms and 421 ms. See [benchmarks](BENCHMARKS.md) and the [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md).
- **Pending hosted CI** The proxy database-loss controls join both one-way cut cases in the recovery lane.
- **Next development action** Connect the cold same-host proxy restart to V008 while the original Paper JVM is still alive with its committed release held. Verify refusal before signed closure, exact standby replay and stale-primary rejection.

The [commercial release plan](COMMERCIAL_RELEASE.md) records the current terms and Java 25 tool evidence. The proposed paid distribution is pending clearance. Technical qualification can continue independently.

See the [consistency model](CONSISTENCY_MODEL.md), [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md) and [development log](DEVELOPMENT_LOG.md) for proof boundaries and reproducers. Commercial activation requires the owner's separate authorization.
