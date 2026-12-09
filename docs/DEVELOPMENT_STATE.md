# Development state

- **Milestone** M6, autonomous protected gameplay on stock Paper and Velocity.
- **Latest hosted-verified baseline** `f831420`, which passed the build, MariaDB and both connected-client lanes in [run 48371892917](https://github.com/Maticcm/FailGuard/actions/runs/48371892917).
- **Active task** Connect proxy-issued signed release permits to the primary's Netty packet drain and remove the test release marker.
- **Completed in the baseline** Forced standby prepare, fenced SQL commitment, signed proxy closure for replacement ownership, read-only client recovery and interruption tests before durability and during packet delivery. These paths are exercised by pinned fixtures. The two production entry points advertise unavailable protection.
- **Remaining M6 gates** Autonomous packet-release authorization, failure detection, recovery across asymmetric partitions and proxy restart, representative performance and qualified production artifacts. M7 through M13 remain in the [technical roadmap](ROADMAP.md).
- **Verification** Nine MariaDB 11.8.6 tests passed. This increment also passed six local stock Paper 26.3 build 273 and Velocity 4.3.1 build 45 cases. Both clients were refused with staged data and no proof, then verified committed state after readiness publication. The local baseline clean build passed six storage tests and two packaging tests.
- **Performance** The pinned withdrawal fixture measured 567–630 ms input-to-commit with 40 ms of injected delay each way and 12.47–13.29 s to independently verify read-only recovery. These are individual samples, with live gameplay performance still unqualified.
- **Pending hosted CI** [Run 48377165317](https://github.com/Maticcm/FailGuard/actions/runs/48377165317) was queued at `26758ae`. Earlier incremental runs passed build and MariaDB before being superseded.
- **Next development action** Have Velocity sign the commit head only while its frontend route is live. Have Paper wait for exact proof before releasing packets. Verify withheld, complete and partial delivery with a real client.

The [commercial release plan](COMMERCIAL_RELEASE.md) records the current terms and Java 25 tool evidence. The proposed paid distribution is pending clearance. Technical qualification can continue independently.

See the [consistency model](CONSISTENCY_MODEL.md), [distributed fixture](DISTRIBUTED_PAPER_FIXTURE.md) and [development log](DEVELOPMENT_LOG.md) for proof boundaries and reproducers. Commercial activation requires the owner's separate authorization.
