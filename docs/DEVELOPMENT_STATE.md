# Development state

- **Milestone** M6, autonomous protected gameplay on stock Paper and Velocity.
- **Latest hosted-verified baseline** `5dd7b53`, which passed all seven jobs in [run 48622606617](https://github.com/Maticcm/FailGuard/actions/runs/48622606617), including proxy database loss through expiry.
- **Latest locally verified code** Both serving-proxy crashes recovered read-only through V008 with the original Paper process alive and its old release rejected. Fourteen real MariaDB tests passed. The combined foundation and synchronization inventory tree passed a clean ordinary build in an isolated worktree.
- **Active task** Qualify a shared database outage across all participants. Continue reviewing and integrating verified AGENT-02 pull requests.
- **Parallel work** AGENT-02 owns synchronization and storage development on `agent02/*`. Track shared contracts and verified pull requests in [coordination](COORDINATION.md).
- **Completed in the baseline** Forced standby prepare, fenced SQL commitment, signed proxy closure for replacement ownership, read-only client recovery and interruption tests before durability and during packet delivery. These paths are exercised by pinned fixtures. The two production entry points advertise unavailable protection.
- **Remaining M6 gates** Qualify input and effect boundaries, shared database outages and wider network faults, restart during drain or a multistep incident, representative performance and the production artifacts. M7 through M13 remain in the [technical roadmap](ROADMAP.md).
- **Verification** The local proxy suite exercised two transfer directions. A fresh proxy JVM denied admission in both live revocation cases. The four committed drain crash cases required stock Velocity to observe transport loss, close the old route and then wait for signed readiness. The client independently verified restored state. The local baseline clean build passed six storage tests and two packaging tests.
- **Performance** Read-only recovery after one-way backend cuts verified in 14.40 s and 14.02 s. Whole-process suspension verified in 14.20 s and 13.96 s. Earlier event-to-commit samples with preloaded credentials took 181 ms and 421 ms. See [benchmarks](BENCHMARKS.md) and the [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md).
- **Pending hosted CI** The proxy database-loss controls join both one-way cut cases in the recovery lane.
- **Next development action** Isolate every participant from MariaDB at a held release. Preserve closure and journal state through timeouts, then reconnect the participants and recover strictly from the authoritative SQL decision.

The [commercial release plan](COMMERCIAL_RELEASE.md) records the current terms and Java 25 tool evidence. The proposed paid distribution is pending clearance. Technical qualification can continue independently.

See the [consistency model](CONSISTENCY_MODEL.md), [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md) and [development log](DEVELOPMENT_LOG.md) for proof boundaries and reproducers. Commercial activation requires the owner's separate authorization.
