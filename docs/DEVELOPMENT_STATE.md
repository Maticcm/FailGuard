# Development state

- **Milestone** M6, autonomous protected gameplay on stock Paper and Velocity.
- **Latest hosted-verified baseline** `dd10d3f`, which passed all eight jobs in [run 48628115823](https://github.com/Maticcm/FailGuard/actions/runs/48628115823), including database-link loss and proxy death during partial release.
- **Latest locally verified code** Both serving-proxy crash trials resumed the committed read-only view after the independent client received exactly one packet. The old primary rejected both stale drains. The shared database-link outage controls also passed.
- **Active task** Qualify actual MariaDB process failures and integrate eligible AGENT-02 pull requests. The shared committed-head reference passed MariaDB verification.
- **Parallel work** Inventory [#2](https://github.com/Maticcm/FailGuard/pull/2), offline Anvil inspection [#4](https://github.com/Maticcm/FailGuard/pull/4) and resumable staging [#5](https://github.com/Maticcm/FailGuard/pull/5) are merged. AGENT-02 owns the remaining synchronization and storage work. See [coordination](COORDINATION.md).
- **Completed in the baseline** Forced standby prepare, fenced SQL commitment, signed proxy closure for replacement ownership, read-only client recovery and interruption tests before durability and during packet delivery. These paths are exercised by pinned fixtures. The two production entry points advertise unavailable protection.
- **Remaining M6 gates** Qualify input and effect boundaries, abrupt database process loss and wider network faults, repeated restart during one incident, representative performance and the production artifacts. M7 through M13 remain in the [technical roadmap](ROADMAP.md).
- **Verification** The local proxy suite exercised two transfer directions. A fresh proxy JVM denied admission in both live revocation cases. The four committed drain crash cases required stock Velocity to observe transport loss, close the old route and then wait for signed readiness. The client independently verified restored state. The local baseline clean build passed six storage tests and two packaging tests.
- **Performance** Read-only recovery after one-way backend cuts verified in 14.40 s and 14.02 s. Whole-process suspension verified in 14.20 s and 13.96 s. Earlier event-to-commit samples with preloaded credentials took 181 ms and 421 ms. See [benchmarks](BENCHMARKS.md) and the [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md).
- **Pending hosted CI** The dedicated database connectivity lane runs proxy-only and cluster-wide cuts. The restart lane runs both serving-proxy cases.
- **Next development action** Add a disposable MariaDB process kill and restart under the connected cluster runner. Preserve the authoritative SQL decision and standby journal across the restart.

The [commercial release plan](COMMERCIAL_RELEASE.md) records the current terms and Java 25 tool evidence. The proposed paid distribution is pending clearance. Technical qualification can continue independently.

See the [consistency model](CONSISTENCY_MODEL.md), [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md) and [development log](DEVELOPMENT_LOG.md) for proof boundaries and reproducers. Commercial activation requires the owner's separate authorization.
