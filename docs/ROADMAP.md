# FailGuard technical roadmap

See the [public roadmap](../ROADMAP.md) for product requirements, evidence and generated progress.

AGENT-02 owns M8 implementation and the synchronization and storage work in M11. The lead owns the authoritative path. See [coordination](COORDINATION.md) for interfaces and pull request review.

| Milestone | Depends on | Status | Exit gate |
| --- | --- | --- | --- |
| M0 Planning | — | Recorded | Plan, feasibility, risks and execution gates exist before code |
| M1 Foundation | M0 | Verified locally | Wrapper, tests, two JARs, CI and observed stock-server startup where available |
| M2 Feasibility | M1 | Live transfer traced, detached progression replay verified, live recovery open | Reproducible tick/capture/restore/egress experiments and explicit gaps |
| M3 Primitives | M1, M2 design | Verified locally | Corruption, ordering, idempotency and torn writes tested |
| M4 Database | M3 | Standalone ownership and commit coordination verified | Real MariaDB race, stale epoch and ambiguous commit tests pass |
| M5 Transport | M3, M4 | TLS prepare fixture verified | Authenticated bounded streams, resume and durable receipt tests |
| M6 First protected operation | M2–M5 | Installed cluster startup verified one live SQL writer and a mutually authenticated initial replica receiver. The connected fixture verifies serial effects and recovery under the installed fences | Wire configured primary gameplay, authenticated replica reconstruction, protected writes and a second failover into the installable experimental alpha |
| M7 Gameplay coverage | M6 | Planned | Independent state and item/economy conservation suite passes |
| M8 Files/world baseline | M6 for activation | Linux and Windows verified offline deployment synchronization, retained-content reuse, missing-byte-only retries and exact committed recovery pins. Failed dirty-marker writes and interrupted discovery preserve pending reconciliation. | Qualify runtime deployment, rollback, world activation and authenticated transfer |
| M9 Failover | M7, M8 | Planned | Gameplay probe via Velocity, safe authority and long-recovery incidents |
| M10 Maintenance/failback | M9 | Planned | Persisted preparation, isolation and handoff fault tests |
| M11 Optimization | M8, M10 | Local retained content reused in native end-to-end staging. Local disk headroom, required admission slots, cleanup and read-only pruning verified independently | Qualify lifecycle retention, native equivalence, undo and connected resource budgets |
| M12 Admin/observability | M9–M11 | Local fetch and startup diagnostics implemented independently | Guided installation, cluster metrics and administration, permission and redaction suite |
| M13 Hardening | M7–M12 | Planned | Repeated real-cluster chaos, compatibility, security, upgrades and measured claims |

First experiment passed on Paper 26.3 build 273. A direct block mutation was visible at tick end without BlockPlaceEvent. Next reproduce a native save/restore comparison and trace outbound ordering, freeze and restore-before-activation. Keep all probes out of production plugin artifacts.


M2 evidence: the bounded connected transaction captures native progression and holds its authoritative packets through fenced commitment. See the M6 fixture for recovery evidence.

The local WAL retains its operating-system writer lock after a rejected same-JVM open through either the original path or a hard link. Linux and Windows tests use an independent process to inspect the lock. [Journal](JOURNAL.md)

The standby journal withholds its signed receipt on Linux ENOSPC. Reopen repairs the incomplete frame and preserves the earlier committed prefix. Connected Paper clients observed no held effects and recovered the SQL-selected baseline after primary death with the standby journal filesystem still full. Other storage faults and platform power loss remain open. [Connected fixture](DISTRIBUTED_PAPER_FIXTURE.md#standby-journal-disk-exhaustion)


M6 crash fixture: see [two-Paper recovery](DISTRIBUTED_PAPER_FIXTURE.md) for signed route closure, staged recovery, client evidence and the open fault envelope.

TEST-04: local fixture setup can reuse [verified archives](TESTING.md). Scheduled chaos and release qualification remain open.

The installed Paper JAR supplies quick-move admission, the bounded encoded output fence, native checkpoint capture, fenced commit and verified batch release. The shipped Velocity service signs the exact head for an active route. The serial fixture verifies independent input mismatches, lost SQL reply readback and refusal to reuse a consumed batch against an open route. General admission, proxy routing and recovery still require qualification through shipped entry points. [Connected fixture](DISTRIBUTED_PAPER_FIXTURE.md)

The stock play-to-configuration terminal packet changes the encoder during a held operation. The connected fixture closes the socket with the transition and held effects withheld, then independently verifies committed recovery in both transfer directions. [Fixture](DISTRIBUTED_PAPER_FIXTURE.md)

M6 performance evidence includes phase-separated connected transactions over loopback and controlled delay. See [benchmarks](BENCHMARKS.md) for the cold measurements and the remaining workload qualification.

Integration-branch CI allows an active fault matrix to finish while a newer commit is queued. Feature branches run the same checks through their pull requests. See the [CI test strategy](TESTING.md) for trigger scope and command coverage.

Connected qualification records run and case exit states. The detached supervisor preserves the command outcome after its launcher returns. Client logs supplement the terminal result. Local verification uses disjoint loopback ranges and coordinated heavyweight fixture windows. Hosted CI qualifies review-ready changes and integration checkpoints. [Test runners](TESTING.md) · [Coordination](COORDINATION.md)

The reliability [fault coverage matrix](FAULT_COVERAGE.md) distinguishes scoped, experimental and missing evidence for TEST-02/03/04. The serial fixture additionally inspects MariaDB directly after the connected recovery check. General writable recovery and qualification under combined faults remain open.

The test-client lockfile has a repeatable advisory and CycloneDX evidence command. Release-artifact provenance and qualification remain M13 gates. [Dependency evidence](DEPENDENCIES.md#connected-client-dependency-qualification)

The shipped Paper replacement service selects signed closure, acquires the next epoch and reconciles the local journal. The recovery service retains and pins its exact SQL-verified lineage before staging the native player files and applying the chest. A separate fixture deployment manifest identifies the approved plugin. Paper verifies every pinned member before readiness and read-only admission. Full runtime promotion, complete deployment coverage, broader world and entity recovery and safe writable promotion remain open. [Connected fixture](DISTRIBUTED_PAPER_FIXTURE.md)

Installed Velocity autonomously closes the bound frontend after backend socket loss and publishes its signed closure while holding boot custody. The same worker evaluates simulation, link and ownership evidence in the qualified supervision profiles. A separate bounded worker revalidates the signed standby route at login and while a frontend remains connected. The serial control pauses the probe poll through read-only recovery. Runtime telemetry production and successor closure orchestration still require integration. [Connected fixture](DISTRIBUTED_PAPER_FIXTURE.md)

Hosted run [48519937350](https://github.com/Maticcm/FailGuard/actions/runs/48519937350) verified the build, MariaDB, both stock-server lanes and the shipped fetch command for the phase-instrumented fixture.

The simulation health store supplies independent heartbeat ages to the experimental watchdog. The shipped Velocity closure service confirms that the old frontend is closed before signing and retries transient publication failures. The connected fixture exercises tick-thread and whole-process stalls, including a timed-out standby closure read while the primary is suspended. [Health evidence](DATABASE_OWNERSHIP.md#separate-simulation-liveness) · [Connected fixture](DISTRIBUTED_PAPER_FIXTURE.md)

The [backend partition fixture](DISTRIBUTED_PAPER_FIXTURE.md) holds one authorized release through each one-way cut and rejects frontend traffic on its reserved backend health channel.

The [database-loss fixture](DISTRIBUTED_PAPER_FIXTURE.md) verifies that an expired lease cannot bypass signed frontend closure, even when both Paper processes can still read MariaDB.

The [boot custody store](DATABASE_OWNERSHIP.md#proxy-boot-succession) fences a superseded proxy's readiness across consecutive database boot claims. The connected fixture verifies the same staged checkpoint across two proxy deaths and admits only the latest signed boot.

The [successor closure store](DATABASE_OWNERSHIP.md#proxy-boot-succession) verifies the exact old owner, current boot and committed head. The [connected restart fixture](DISTRIBUTED_PAPER_FIXTURE.md) verifies read-only recovery after the serving proxy dies before release or after exactly one packet from a committed batch reaches the client.

Installed Velocity claims the [signed boot](DATABASE_OWNERSHIP.md#proxy-boot-succession) under exclusive local custody in every proxied profile. The [connected restart suite](DISTRIBUTED_PAPER_FIXTURE.md) exercises lock contention, refusal of a reused session and fresh checkpoint readiness. Release and readiness refuse authority without a verified current boot.

M8 can consume the [immutable committed head](DATABASE_OWNERSHIP.md#committed-checkpoint-reference) to identify its candidate checkpoint. The local catalog can retain and pin an exact head and deployment. The first [detached recovery-member profile](CONTENT_CATALOG.md#detached-recovery-member-preparation) verifies a bounded authority selection and returns local publication evidence. Deployment/replica integration, cross-host evidence and activation remain open.

The [detached replica worker](OFFLINE_PIPELINE.md#detached-replacement-replica) composes that profile with exact staged deployment verification and required local admission on one or two filesystems. Its local readiness handoff supplies a verified private journal under exclusive custody. The Paper prepare endpoint accepts that held journal and reconciles the preceding exact SQL decision for serial writes. Native Windows qualification covers restart and stale-attempt rejection. Configured alpha startup, live replica isolation, peer authentication, and protected-write recovery remain integration gates.
