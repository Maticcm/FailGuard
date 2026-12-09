# Development state

- **Milestone** M6, autonomous protected gameplay on stock Paper and Velocity.
- **Latest hosted-verified baseline** `f831420`, which passed the build, MariaDB and both connected-client lanes in [run 48371892917](https://github.com/Maticcm/FailGuard/actions/runs/48371892917).
- **Latest locally verified code** The connected release increment in this commit. `fad2e0a` separately passed build, nine MariaDB tests and the hosted proxy lane.
- **Active task** Make stock Velocity detect the established primary backend's abrupt disconnection. Verify a fresh proxy process also refuses the existing stream until it verifies authority for its own session.
- **Completed in the baseline** Forced standby prepare, fenced SQL commitment, signed proxy closure for replacement ownership, read-only client recovery and interruption tests before durability and during packet delivery. These paths are exercised by pinned fixtures. The two production entry points advertise unavailable protection.
- **Remaining M6 gates** Autonomous fault detection, recovery across asymmetric partitions and proxy restart, representative performance and qualified production artifacts. M7 through M13 remain in the [technical roadmap](ROADMAP.md).
- **Verification** Nine MariaDB 11.8.6 tests passed. Six stock Paper 26.3 build 273 and Velocity 4.3.1 build 45 cases verified readiness and signed release in both transfer directions. The client saw its first effect 2–24 ms after Paper verified the release permit in four trials. The local baseline clean build passed six storage tests and two packaging tests.
- **Performance** The pinned withdrawal fixture measured 567–630 ms input-to-commit with 40 ms of injected delay each way and 12.47–13.29 s to independently verify read-only recovery. These are individual samples, with live gameplay performance still unqualified.
- **Pending hosted CI** [Run 48377770106](https://github.com/Maticcm/FailGuard/actions/runs/48377770106) was still running the Paper crash lane at `fad2e0a`. The local signed-release changes are queued for hosted verification on push.
- **Next development action** Wire the pinned Velocity disconnect event for an established primary route to signed closure. In the full and partial release cases, kill the primary and require Velocity to detect the loss without a supervisor revocation signal. Prove a new proxy session refuses stale routes.

The [commercial release plan](COMMERCIAL_RELEASE.md) records the current terms and Java 25 tool evidence. The proposed paid distribution is pending clearance. Technical qualification can continue independently.

See the [consistency model](CONSISTENCY_MODEL.md), [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md) and [development log](DEVELOPMENT_LOG.md) for proof boundaries and reproducers. Commercial activation requires the owner's separate authorization.
