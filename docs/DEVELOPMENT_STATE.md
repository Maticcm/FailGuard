# Development state

- **Milestone** M6, autonomous protected gameplay on stock Paper and Velocity.
- **Latest hosted-verified baseline** `5cf3e77`, which passed the build, MariaDB and both connected-client lanes in [run 48381476799](https://github.com/Maticcm/FailGuard/actions/runs/48381476799).
- **Latest locally verified code** The corrected receipt fixture held 77 and 92 outbound objects and passed both directions. The decoded input boundary at `4d93914` passed both direct commit cases, all six Velocity cases, withdrawal baseline rollback and receipt loss. Both stock consoles and Paper chat verified fetch at `1e1430c`.
- **Active task** Measure live commit phases on an ordinary loopback connection and with controlled delay.
- **Completed in the baseline** Forced standby prepare, fenced SQL commitment, signed proxy closure for replacement ownership, read-only client recovery and interruption tests before durability and during packet delivery. These paths are exercised by pinned fixtures. The two production entry points advertise unavailable protection.
- **Remaining M6 gates** Establish scoped input and effect boundaries, fault detection during stalls and partitions, recovery after proxy restart, representative performance and qualified production artifacts. M7 through M13 remain in the [technical roadmap](ROADMAP.md).
- **Verification** The local proxy suite exercised two transfer directions. A fresh proxy JVM denied admission in both live revocation cases. The four committed drain crash cases required stock Velocity to observe transport loss, close the old route and then wait for signed readiness. The client independently verified restored state. The local baseline clean build passed six storage tests and two packaging tests.
- **Performance** The pinned withdrawal fixture measured 567–630 ms input-to-commit with 40 ms of injected delay each way and 12.47–13.29 s to independently verify read-only recovery. These are individual samples, with live gameplay performance still unqualified.
- **Pending hosted CI** [Run 48516179352](https://github.com/Maticcm/FailGuard/actions/runs/48516179352) passed build, MariaDB, stock Velocity and fetch. Its Paper lane recorded bounded hold exhaustion in the one-way receipt fault. The isolated terrain regression fix is queued on push.
- **Next development action** Record main-thread capture and allocation, full capture tick duration, worker wait, lease, TLS setup, encoding, force/receipt and SQL decision. Compare real connected withdrawal cases with `-Boundary after-commit -Direction withdrawal` at zero and 40 ms per direction. Optimize the observed critical path while keeping commit and release fences intact.

The [commercial release plan](COMMERCIAL_RELEASE.md) records the current terms and Java 25 tool evidence. The proposed paid distribution is pending clearance. Technical qualification can continue independently.

See the [consistency model](CONSISTENCY_MODEL.md), [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md) and [development log](DEVELOPMENT_LOG.md) for proof boundaries and reproducers. Commercial activation requires the owner's separate authorization.
