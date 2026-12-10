# Development state

- **Milestone** M6, autonomous protected gameplay on stock Paper and Velocity.
- **Latest hosted-verified baseline** `5dd7b53`, which passed all seven jobs in [run 48622606617](https://github.com/Maticcm/FailGuard/actions/runs/48622606617), including proxy database loss through expiry.
- **Latest locally verified code** Both connected scenarios disconnected every participant from MariaDB, refused admission and recovered the SQL-committed read-only view after restoring connectivity. Both serving-proxy crashes also passed with V008.
- **Active task** Exercise the crash of a serving proxy during partial packet release and qualify database process failures. Continue reviewing verified AGENT-02 pull requests.
- **Parallel work** Inventory [#2](https://github.com/Maticcm/FailGuard/pull/2), offline Anvil inspection [#4](https://github.com/Maticcm/FailGuard/pull/4) and resumable staging [#5](https://github.com/Maticcm/FailGuard/pull/5) are merged. AGENT-02 owns the remaining synchronization and storage work. See [coordination](COORDINATION.md).
- **Completed in the baseline** Forced standby prepare, fenced SQL commitment, signed proxy closure for replacement ownership, read-only client recovery and interruption tests before durability and during packet delivery. These paths are exercised by pinned fixtures. The two production entry points advertise unavailable protection.
- **Remaining M6 gates** Qualify input and effect boundaries, abrupt database process loss and wider network faults, restart during drain or a multistep incident, representative performance and the production artifacts. M7 through M13 remain in the [technical roadmap](ROADMAP.md).
- **Verification** The local proxy suite exercised two transfer directions. A fresh proxy JVM denied admission in both live revocation cases. The four committed drain crash cases required stock Velocity to observe transport loss, close the old route and then wait for signed readiness. The client independently verified restored state. The local baseline clean build passed six storage tests and two packaging tests.
- **Performance** Read-only recovery after one-way backend cuts verified in 14.40 s and 14.02 s. Whole-process suspension verified in 14.20 s and 13.96 s. Earlier event-to-commit samples with preloaded credentials took 181 ms and 421 ms. See [benchmarks](BENCHMARKS.md) and the [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md).
- **Pending hosted CI** The dedicated database connectivity lane runs proxy-only and cluster-wide cuts. The restart lane runs both serving-proxy cases.
- **Next development action** Kill the serving proxy after the independent client observes exactly one committed packet and before it receives the remaining batch. Require the replacement to obtain exclusive custody and publish successor closure, then verify exact read-only recovery.

The [commercial release plan](COMMERCIAL_RELEASE.md) records the current terms and Java 25 tool evidence. The proposed paid distribution is pending clearance. Technical qualification can continue independently.

See the [consistency model](CONSISTENCY_MODEL.md), [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md) and [development log](DEVELOPMENT_LOG.md) for proof boundaries and reproducers. Commercial activation requires the owner's separate authorization.
