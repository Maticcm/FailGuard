# Development state

- **Milestone** M6, autonomous protected gameplay on stock Paper and Velocity.
- **Latest hosted-verified baseline** `5cf3e77`, which passed the build, MariaDB and both connected-client lanes in [run 48381476799](https://github.com/Maticcm/FailGuard/actions/runs/48381476799).
- **Latest locally verified code** The decoded input boundary passed both direct commit cases, all six Velocity cases and withdrawal baseline rollback and receipt loss. Both stock consoles and Paper chat verified fetch at `1e1430c`.
- **Active task** Fix the Linux receipt-return control that exhausted the bounded gameplay output hold before the expected timeout.
- **Completed in the baseline** Forced standby prepare, fenced SQL commitment, signed proxy closure for replacement ownership, read-only client recovery and interruption tests before durability and during packet delivery. These paths are exercised by pinned fixtures. The two production entry points advertise unavailable protection.
- **Remaining M6 gates** Establish scoped input and effect boundaries, fault detection during stalls and partitions, recovery after proxy restart, representative performance and qualified production artifacts. M7 through M13 remain in the [technical roadmap](ROADMAP.md).
- **Verification** The local proxy suite exercised two transfer directions. A fresh proxy JVM denied admission in both live revocation cases. The four committed drain crash cases required stock Velocity to observe transport loss, close the old route and then wait for signed readiness. The client independently verified restored state. The local baseline clean build passed six storage tests and two packaging tests.
- **Performance** The pinned withdrawal fixture measured 567–630 ms input-to-commit with 40 ms of injected delay each way and 12.47–13.29 s to independently verify read-only recovery. These are individual samples, with live gameplay performance still unqualified.
- **Pending hosted CI** [Run 48516179352](https://github.com/Maticcm/FailGuard/actions/runs/48516179352) passed build, MariaDB, stock Velocity and fetch. Its Paper lane recorded bounded hold exhaustion in the one-way receipt fault. The new input-boundary run is queued on push.
- **Next development action** Keep the receipt-loss control within a finite test resource budget while recording the packet mix at timeout or overflow. Run both directions locally and examine the hosted regression. Then measure the complete live commit phases.

The [commercial release plan](COMMERCIAL_RELEASE.md) records the current terms and Java 25 tool evidence. The proposed paid distribution is pending clearance. Technical qualification can continue independently.

See the [consistency model](CONSISTENCY_MODEL.md), [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md) and [development log](DEVELOPMENT_LOG.md) for proof boundaries and reproducers. Commercial activation requires the owner's separate authorization.
