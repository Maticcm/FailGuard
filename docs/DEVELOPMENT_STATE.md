# Development state

- **Milestone** M6, autonomous protected gameplay on stock Paper and Velocity.
- **Latest hosted-verified baseline** `5cf3e77`, which passed the build, MariaDB and both connected-client lanes in [run 48381476799](https://github.com/Maticcm/FailGuard/actions/runs/48381476799).
- **Latest locally verified code** Both live proxy cases confirmed that a real verified permit becomes unusable after route closure and ownership turnover. One-way receipt loss passed in both directions at `9dc0b50`. Fetch passed both stock consoles and the authorized and denied Paper chat paths at `1e1430c`.
- **Active task** Move the protected input boundary ahead of stock Paper's packet handler and reject stale menu revisions and unsupported gameplay input.
- **Completed in the baseline** Forced standby prepare, fenced SQL commitment, signed proxy closure for replacement ownership, read-only client recovery and interruption tests before durability and during packet delivery. These paths are exercised by pinned fixtures. The two production entry points advertise unavailable protection.
- **Remaining M6 gates** Establish scoped input and effect boundaries, fault detection during stalls and partitions, recovery after proxy restart, representative performance and qualified production artifacts. M7 through M13 remain in the [technical roadmap](ROADMAP.md).
- **Verification** The local proxy suite exercised two transfer directions. A fresh proxy JVM denied admission in both live revocation cases. The four committed drain crash cases required stock Velocity to observe transport loss, close the old route and then wait for signed readiness. The client independently verified restored state. The local baseline clean build passed six storage tests and two packaging tests.
- **Performance** The pinned withdrawal fixture measured 567–630 ms input-to-commit with 40 ms of injected delay each way and 12.47–13.29 s to independently verify read-only recovery. These are individual samples, with live gameplay performance still unqualified.
- **Pending hosted CI** [Run 48515013792](https://github.com/Maticcm/FailGuard/actions/runs/48515013792) passed build and MariaDB at `9dc0b50`. The real-server lanes were still running. The earlier fetch run was superseded and the new run retains that coverage.
- **Next development action** Wire the pinned input handler to arm egress before the one agreed quick-move reaches the tick thread. Send a stale menu revision before the valid input. Independently attempt another mutation after recovery and verify the restored view is read-only. Then instrument timings on the complete live path.

The [commercial release plan](COMMERCIAL_RELEASE.md) records the current terms and Java 25 tool evidence. The proposed paid distribution is pending clearance. Technical qualification can continue independently.

See the [consistency model](CONSISTENCY_MODEL.md), [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md) and [development log](DEVELOPMENT_LOG.md) for proof boundaries and reproducers. Commercial activation requires the owner's separate authorization.
