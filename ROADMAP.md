# FailGuard Development Roadmap

FailGuard is building active-passive Minecraft clustering for two stock Paper servers, one Velocity proxy and one shared MariaDB database. Production protection remains disabled.

| Status | Meaning |
| --- | --- |
| [x] | Implemented and verified within the requirement's stated scope |
| [ ] | Not implemented |
| 🟡 | Partially implemented |
| 🧪 | Experimental or feasibility proven |
| 🔴 | Blocked by an unresolved dependency |

The denominator counts individually tracked requirements. Only `[x]` contributes to completion. Verified foundation work does not establish production readiness. Add, reopen or remove an item when its actual scope changes. The [technical roadmap](docs/ROADMAP.md) tracks engineering dependencies and exit gates.

The [development coordination guide](docs/COORDINATION.md) records ownership of the authoritative gameplay and synchronization workstreams.

<!-- roadmap-progress:start -->
**Overall implementation progress** · `███░░░░░░░░░░░░░░░░░` **18.1%**

**15/83** verified requirements · **18** partial · **18** experimental · **2** blocked · **30** not implemented

| Category | Verified | Progress | 🟡 | 🧪 | 🔴 | Open |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Core architecture and project foundation | 2/5 | 40.0% | 1 | 0 | 0 | 2 |
| Paper and Velocity integration | 2/4 | 50.0% | 0 | 1 | 0 | 1 |
| Native gameplay state capture and restoration | 0/4 | 0.0% | 0 | 4 | 0 | 0 |
| Tick-accurate replication | 1/3 | 33.3% | 0 | 1 | 1 | 0 |
| Durable transaction journals | 1/3 | 33.3% | 0 | 1 | 0 | 1 |
| Distributed commit protocol | 1/3 | 33.3% | 1 | 1 | 0 | 0 |
| MariaDB integration and ownership fencing | 1/3 | 33.3% | 1 | 1 | 0 | 0 |
| Player inventory and entity synchronization | 0/3 | 0.0% | 0 | 1 | 0 | 2 |
| World, chunk and region synchronization | 0/4 | 0.0% | 1 | 0 | 0 | 3 |
| Anti-duplication and zero-loss consistency | 1/3 | 33.3% | 0 | 0 | 1 | 1 |
| Automatic failover and failback | 0/3 | 0.0% | 1 | 0 | 0 | 2 |
| Planned maintenance and seamless player transfers | 0/2 | 0.0% | 0 | 0 | 0 | 2 |
| Velocity waiting lobby and reconnection handling | 0/2 | 0.0% | 0 | 1 | 0 | 1 |
| Plugin, configuration and server software synchronization | 1/3 | 33.3% | 2 | 0 | 0 | 0 |
| File hashing, Merkle trees and integrity verification | 1/3 | 33.3% | 1 | 1 | 0 | 0 |
| Incremental synchronization and binary deltas | 0/2 | 0.0% | 1 | 1 | 0 | 0 |
| Compression, deduplication and bandwidth optimization | 0/2 | 0.0% | 1 | 1 | 0 | 0 |
| Intelligent chunk prioritization and predictive caching | 0/2 | 0.0% | 1 | 1 | 0 | 0 |
| World pruning and storage management | 0/3 | 0.0% | 2 | 1 | 0 | 0 |
| Performance and adaptive resource management | 1/4 | 25.0% | 0 | 1 | 0 | 2 |
| Network resilience and automatic recovery | 0/2 | 0.0% | 0 | 1 | 0 | 1 |
| Setup wizard and administrative commands | 0/2 | 0.0% | 1 | 0 | 0 | 1 |
| Monitoring, diagnostics and Discord notifications | 0/2 | 0.0% | 1 | 0 | 0 | 1 |
| Administrative dashboard | 0/1 | 0.0% | 0 | 0 | 0 | 1 |
| Security and authentication | 0/3 | 0.0% | 0 | 0 | 0 | 3 |
| Third-party plugin compatibility | 0/2 | 0.0% | 0 | 0 | 0 | 2 |
| Automated testing, CI/CD and chaos testing | 1/4 | 25.0% | 3 | 0 | 0 | 0 |
| Documentation and deployment | 1/3 | 33.3% | 0 | 0 | 0 | 2 |
| Commercial licensing and release preparation | 1/3 | 33.3% | 0 | 0 | 0 | 2 |
<!-- roadmap-progress:end -->

## Current verification

- **Current development phase**: Integration research and replication foundations
- **Current engineering milestone**: M6, two-Paper crash recovery and independent serving fence
- **Latest verified test results**: Installed stock plugins started one live SQL writer and a mutually authenticated standby receiver on Ubuntu WSL. Installed admission and release previously passed the two Windows serial fixture cases. [Development log](docs/DEVELOPMENT_LOG.md) · [Experimental setup](docs/ALPHA.md)
- **Known blockers**: Wider gameplay coverage, live writes after reconnect, broader storage-fault qualification, and cross-host proxy custody remain open.
- **Production readiness**: Research and development. Protected operation is disabled.

## Core architecture and project foundation

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| CORE-01 | [x] | Pinned Java 25 and checksummed Gradle Wrapper | Both plugin JARs build with the repository wrapper. [Build](README.md#build) |
| CORE-02 | [x] | Independent stock-server plugin packaging | Paper and Velocity lifecycle JARs loaded on the pinned stock builds. [Compatibility](docs/COMPATIBILITY.md) |
| CORE-03 | 🟡 | Two-node active-passive runtime | Modules and design exist. Shared ownership, capture and routing are disconnected from production lifecycle. |
| CORE-04 | [ ] | Production resource lifecycle and module packaging | Wire workers, health and cleanup into both runtime entry points. Keep native adapters isolated and avoid mandatory daemons or forks. |
| CORE-05 | [ ] | Version contracts and safe upgrades | Negotiate protocol, schema, journal, snapshot, manifest, deployment and build compatibility. Test migration and rollback policies. |

## Paper and Velocity integration

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| HOST-01 | [x] | Pinned Paper lifecycle entry point | Observed startup on stock Paper 26.3 build 273. [Compatibility](docs/COMPATIBILITY.md) |
| HOST-02 | [x] | Pinned Velocity lifecycle entry point | Verified stock Velocity 4.3.1 build 45 on Windows and Ubuntu WSL. The installed protected entry point rejects a same-version JAR with changed bytes. [Compatibility](docs/COMPATIBILITY.md) |
| HOST-03 | 🧪 | Backend admission and proxy routing fences | Installed Velocity holds local boot custody, rechecks signed standby readiness at login and closes a frontend whose bound proof loses authority. Connected cases cover paired proxy deaths and refusal before fresh readiness. Broader reboot sequences and cross-host custody remain open. [Fixture](docs/DISTRIBUTED_PAPER_FIXTURE.md) · [Boot proofs](docs/DATABASE_OWNERSHIP.md#proxy-boot-succession) |
| HOST-04 | [ ] | Exact-build adapter capability registry | Gate versions at runtime and publish qualified Paper, Velocity, JDK, OS and architecture combinations. |

## Native gameplay state capture and restoration

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| NATIVE-01 | 🧪 | Bounded chest transfer after-images | The installed Paper plugin captures the detached native checkpoint on its owning thread and encodes it on an I/O worker. The direct baseline test compares the full checkpoint against the original typed adapter. Connected clients verify read-only recovery of native item state in both directions. Broader state coverage and writable activation remain open. [Fixture](docs/DISTRIBUTED_PAPER_FIXTURE.md) |
| NATIVE-02 | 🧪 | Authoritative packet tracing and gating | The shipped Paper gate rejects seven quick-move mismatches and arms the output fence before forwarding the offered click. Independent clients require the matching release witness before inventory, advancement and recipe effects on the same connection. Other gameplay and multi-client effect boundaries remain open. [Fixture](docs/DISTRIBUTED_PAPER_FIXTURE.md) |
| NATIVE-03 | 🧪 | Native advancement and recipe state closure | The installed Paper adapter captures persistent advancements and normalized recipe state. The pinned fixture restores them on another Paper JVM and observes the client projection. Arbitrary plugin and datapack rewards remain unqualified. [Fixture](docs/DISTRIBUTED_PAPER_FIXTURE.md) |
| NATIVE-04 | 🧪 | Restore-before-simulation activation | Shipped Paper verifies and pins the exact committed lineage, restores player files and the native chest from the pinned head, and rechecks custody and readiness at read-only admission. Full simulation barriers, deployment coverage and writable activation remain open. [Fixture](docs/DISTRIBUTED_PAPER_FIXTURE.md) |

## Tick-accurate replication

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| TICK-01 | [x] | Immutable tick identity and bounded deterministic codec | Standalone tests verify deterministic bytes and record immutability. [Journal](docs/JOURNAL.md) |
| TICK-02 | 🔴 | Pipelined native tick capture and after-image propagation | Requires proven mutation coverage, ordering and complete effect gating. |
| TICK-03 | 🧪 | Checkpoint-bound replay and protected degraded mode | The bounded fixture preserves the captured Paper tick, holds detached encoded effects and restores the verified committed prefix. It rejects stale menu revisions and identical input replay. Continued protected gameplay, general simulation boundaries and production degraded-mode policy remain open. [Fixture](docs/DISTRIBUTED_PAPER_FIXTURE.md) |

## Durable transaction journals

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| WAL-01 | [x] | Local forced journal with bounded worker | Process-kill, torn-tail, corruption, ordering, backpressure and replay tests. An independent process verified that same-JVM duplicate opens preserve writer custody on Linux and Windows. [Journal](docs/JOURNAL.md) |
| WAL-02 | [ ] | Retention, segmentation and compaction | Pin referenced frames and snapshots before compaction. Implement atomic lineage replacement and safe cleanup. |
| WAL-03 | 🧪 | Storage durability qualification | A real Linux tmpfs exhaustion test verifies standby receipt refusal, preserved committed bytes and retry after reopen. The connected Paper fixture withholds effects and restores the earlier SQL-selected checkpoint after a partial standby journal write. Other I/O errors, disk device faults and power-loss qualification remain open. [Journal](docs/JOURNAL.md) · [Connected fixture](docs/DISTRIBUTED_PAPER_FIXTURE.md#standby-journal-disk-exhaustion) |

## Distributed commit protocol

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| COMMIT-01 | [x] | Standalone authenticated prepare and MariaDB marker | Nine real MariaDB tests passed with the buffered v1 exchange, including mutual TLS, forced prepare, receipt verification, ambiguous COMMIT readback and replay. [Database evidence](docs/DATABASE_OWNERSHIP.md) |
| COMMIT-02 | 🧪 | Complete distributed gameplay commit | The shipped Paper JAR performs authenticated prepare and the fenced SQL decision. The shipped Velocity service signs the live route permit and Paper verifies it before scheduling the exact held batch. Serial trials require readback after an injected lost SQL reply and reject reuse of the first batch while its permit remains valid. General production activation and fault qualification remain open. [Evidence](docs/DISTRIBUTED_PAPER_FIXTURE.md) |
| COMMIT-03 | 🟡 | Checkpoint reconciliation and receipt key lifecycle | Detached recovery verifies the journal against the SQL head and resolves older prepares. MariaDB readback exposes an immutable, digest-checked checkpoint identity to synchronization. Retention pinning, general plugin application and peer-key rotation remain open. [Evidence](docs/DATABASE_OWNERSHIP.md#committed-checkpoint-reference) |

## MariaDB integration and ownership fencing

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| DB-01 | [x] | Standalone transactional ownership admission | MariaDB 11.8.6 tests cover racing candidates, stale renewals and ownership readback. [Database ownership](docs/DATABASE_OWNERSHIP.md) |
| DB-02 | 🟡 | Fenced commit decisions and runtime reconciliation | MariaDB, Paper and Velocity use signed closure, readiness and exact release authorization in the connected fixture. Production provisioning and full fault qualification remain open. [Evidence](docs/DATABASE_OWNERSHIP.md) |
| DB-03 | 🧪 | Schema migration, pooled connections and outage policy | Both installed Paper roles and Velocity authenticated a dedicated TLS database from persistent local settings. Bootstrap created the existing schema and retained signed boot history across restart. Operational grants, pooled connections and migration rollback remain open. [Experimental setup](docs/ALPHA.md) |

## Player inventory and entity synchronization

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| INV-01 | 🧪 | Player and single-chest inventory state | Stock-server recovery verifies both transfer directions, exact item components and an empty cursor. The fixture accepts one authorized quick-move and refuses stale revisions and new gameplay input after read-only recovery. Writable continuity and active-cursor behavior remain open. [Fixture](docs/DISTRIBUTED_PAPER_FIXTURE.md) |
| INV-02 | [ ] | Player session and gameplay state | Cover dimension, position, movement, health, absorption, hunger, effects, damage timers, experience, progression, sleeping, vehicles and spawn. |
| INV-03 | [ ] | Entity state and relation graphs | Cover identity, equipment, inventories, AI, motion, ownership, passengers and entity lifecycle. |

## World, chunk and region synchronization

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| WORLD-01 | [ ] | Cross-chunk and cross-dimension consistency cuts | Coordinate chunks, containers, entities and player changes as groups. |
| WORLD-02 | [ ] | Native world snapshots and safe staging | Preserve block properties, block entities, redstone, fluids, ticks, POI, structures, rules, time, weather and generator metadata. |
| WORLD-03 | 🟡 | Chunk-aware checkpoint and region handling | The offline parser passed synthetic region, entity, POI, sidecar and unpadded-sector checks. An independent header walk agreed on 1,610 occupied slots in 12 stock Paper terrain files. Native payload validation and checkpoint staging remain open. [Anvil layout](docs/ANVIL_LAYOUT.md) |
| WORLD-04 | [ ] | Incremental world baseline and restore | Build verified checkpoints continuously. Benchmark activation at increasing world size. |

## Anti-duplication and zero-loss consistency

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| SAFE-01 | [x] | Modeled item conservation with durable replay | Standalone tests cover both directions and repeated replay; evidence is scoped to the storage fixture. [Journal](docs/JOURNAL.md) |
| SAFE-02 | 🔴 | Zero-loss supported real gameplay | Prove committed state once, reject unsupported state, fence stale writers and measure independent protocol readiness. |
| SAFE-03 | [ ] | Container and economy conservation matrix | Cover double chests, shift/drag/cursor, crafting, anvil/smithing, trading, hoppers, furnaces, drops, pickups, deaths, ender/entity inventories, rewards and concurrent interactions. |

## Automatic failover and failback

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| FAIL-01 | 🟡 | Failover detection, fencing and route validation | Installed Paper publishes simulation health. Installed Velocity schedules signed releases, withdraws bound routes, selects signed same-host successor closure and verifies read-only admission. Configured primary admission and writable recovery remain open. [Fixture](docs/DISTRIBUTED_PAPER_FIXTURE.md) |
| FAIL-02 | [ ] | Recovery timing and escalation | Measure percentiles and detection separately. Raise a critical incident at 30 seconds and continue safe recovery. |
| FAIL-03 | [ ] | Failback and redundancy restoration | Detached preparation and readiness survive process failure with fresh custody. A private verified seed hands an exclusive journal to the Paper replica prepare endpoint. Configured startup, authenticated activation and fenced protected-write recovery remain open. [Detached replica](docs/OFFLINE_PIPELINE.md#detached-replacement-replica) |

## Planned maintenance and seamless player transfers

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| MAINT-01 | [ ] | Persistent maintenance preparation and scheduling | Prepare, start, status, cancel, estimate, schedule, extend and finish with persisted readiness. |
| MAINT-02 | [ ] | Fenced handoff with rollback and staged upgrades | Drain at final cut, validate deployment compatibility, preserve outage status and measure interruption. |

## Velocity waiting lobby and reconnection handling

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| LOBBY-01 | [ ] | Optional embedded waiting state | Qualify session preservation and protocol support without mandatory extra server. |
| LOBBY-02 | 🧪 | Safe reconnect and redirect fallback | Stock Velocity closes the old frontend and routes a fresh login to the verified read-only standby while the former primary is alive. Automatic kick handling, arbitrary session races and reconnect without a test supervisor remain open. [Evidence](docs/DISTRIBUTED_PAPER_FIXTURE.md) |

## Plugin, configuration and server software synchronization

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| FILES-01 | [x] | File inventory and deployment policy | Post-manifest Linux and Windows jobs verified stopped stock Paper categories, separate roots, exact-byte approvals, native symlinks and NTFS junction refusal. [Verification](docs/SYNCHRONIZATION.md#native-file-policy-qualification) · [Native qualification](https://github.com/Maticcm/FailGuard/actions/runs/48772250830) |
| FILES-02 | 🟡 | Staged install, deletions and revision control | Standalone deployment reconciliation, lineage planning, staging, exact-member integrity receipts and guarded directory/file transitions passed together. Activation and rollback authorization remain open. [Offline pipeline](docs/OFFLINE_PIPELINE.md) |
| FILES-03 | 🟡 | Stable updates and reconciliation | Native Linux and Windows watch events drive exact-byte generation publication before reconciliation acknowledgment. Watch polling retries failed dirty-marker writes; interrupted discovery preserves the durable claim. Hosted pipeline tests verify restart and resume. Runtime scheduling and integration remain open. [Reconciliation](docs/RECONCILIATION.md) · [Offline pipeline](docs/OFFLINE_PIPELINE.md) |

## File hashing, Merkle trees and integrity verification

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| HASH-01 | [x] | BLAKE3-256 integrity primitive | Tested against a published vector and used for journal frame integrity. [Journal](docs/JOURNAL.md) |
| HASH-02 | 🟡 | File and checkpoint manifests with integrity audit | The connected chest fixture pins the SQL-verified lineage and separate fixture deployment. The detached `paper-single-chest/v1` verifier binds the exact members, verifies bytes and parent links, and preserves unrelated reader custody during provider I/O. Complete checkpoint coverage and activation remain open. [Recovery-member verification](docs/CONTENT_CATALOG.md#detached-recovery-member-preparation) · [Synchronization](docs/SYNCHRONIZATION.md#local-deployment-manifests) · [Native qualification](https://github.com/Maticcm/FailGuard/actions/runs/48772250830) |
| HASH-03 | 🧪 | Merkle indexes | In-memory Merkle comparison outperformed a linear baseline on nested 100,000-file manifests and regressed on flat manifests. A persistent rebuildable cache shortened large nested reloads. Representative workload selection remains open. [Benchmark](docs/SYNCHRONIZATION.md#merkle-comparison) |

## Incremental synchronization and binary deltas

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| DELTA-01 | 🟡 | Bounded resumable chunk and file transfer | The offline pipeline resumed staging after receiver process death by spending its one-byte allowance on the missing data. It charged no new download bytes for previously verified chunks and verified final bytes. Authenticated transport, quotas and quarantine remain open. [Offline pipeline](docs/OFFLINE_PIPELINE.md) |
| DELTA-02 | 🧪 | Binary delta evaluation and fallback | Fixed and rolling deltas measured seeded cases and two offline Paper Anvil/NBT revisions. Full compressed transfer beat the uncompressed deltas in the native sample. Native-record and content-defined comparisons remain open. [Fixed-block experiment](docs/FIXED_BLOCK_DELTAS.md) |

## Compression, deduplication and bandwidth optimization

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| BAND-01 | 🧪 | Negotiated compression | Bounded JDK zlib and raw fallback passed tests. Stock Paper samples measured zlib and a development-only Java Zstandard probe. Runtime Zstandard qualification, transport negotiation and live CPU budgets remain open. [Compression experiment](docs/CHUNK_COMPRESSION.md) |
| BAND-02 | 🟡 | Deduplication and stream credit | The detached pipeline verified retained duplicate-content reuse with zero download budget on native Linux and Windows. Fair stream credit, quotas and priority reservation for mandatory traffic remain open. [Retained content](docs/OFFLINE_PIPELINE.md#retained-content-reuse) |

## Intelligent chunk prioritization and predictive caching

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| CACHE-01 | 🟡 | Explainable chunk scoring | Background scoring and a compact persistent observation index passed standalone tests. Required work bypasses background scores. Runtime collection and scheduling remain open. The independent Linux child-process custody probe passed. [Chunk metadata](docs/CHUNK_METADATA.md) |
| CACHE-02 | 🧪 | Bounded candidate prefetch | Deterministic motion and destination planning passed budget, cancellation and synthetic accuracy tests. Cache execution and authoritative integration remain open. [Prefetch experiment](docs/CHUNK_PREFETCH.md) |

## World pruning and storage management

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| PRUNE-01 | 🧪 | Conservative equivalence and operator preview | The read-only evaluator retains candidates with unknown status or missing equivalence evidence in synthetic tests. Native evidence collection and operator integration remain open. [Pruning preview](docs/PRUNE_PREVIEW.md) |
| PRUNE-02 | 🟡 | Coordinated prune, undo and retention | A revisioned protected-area catalog is verified with the read-only preview. Commands, audit, retention and reversible execution remain open. [Pruning preview](docs/PRUNE_PREVIEW.md#protected-area-catalog) |
| PRUNE-03 | 🟡 | Disk headroom and failure cleanup | Local recovery reservations preserve configured bytes and slots. Detached replica deployment admission was tested on one and two native Windows filesystems. Prior deployment generations survived worker termination and Linux filesystem exhaustion. Authoritative retention and unified runtime admission remain open. [Headroom](docs/RECOVERY_HEADROOM.md) · [Detached replica](docs/OFFLINE_PIPELINE.md#detached-replacement-replica) |

## Performance and adaptive resource management

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| PERF-01 | [x] | Reproducible local journal and codec latency baseline | 1,000 recorded samples and allocation estimate on Windows. [Journal](docs/JOURNAL.md) |
| PERF-02 | 🧪 | Native capture measurement | Connected samples separate capture allocations, whole tick duration and commit phases. The installed checkpoint adapter took 2.75 ms and 3.28 ms on the second serial captures. Representative steady-state tick impact, GC and the capture budgets remain open. [Benchmarks](docs/BENCHMARKS.md) |
| PERF-03 | [ ] | Off-thread capture pipeline and adaptive backpressure | Preserve immutable boundaries. Adapt bulk work to MSPT, queue bytes, memory, CPU, GC, disk and WAN latency. |
| PERF-04 | [ ] | Qualified performance objectives | Benchmark nominal 20 TPS and additional capture mean/P99 under 0.5/1 ms; measure recovery and planned transfer targets on representative environments. |

## Network resilience and automatic recovery

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| NET-01 | [ ] | Reconnect, retry and durable transfer resume | Distinguish late/duplicate acknowledgements, preserve credit and recover only from trusted replicas. |
| NET-02 | 🧪 | Fault-aware healing and degraded operation | The shipped Paper output fence closes at count or byte limits and on a native play-to-configuration transition. Connected clients check the release witness before the exact batch in full, prefix and serial delivery. Production healing, representative memory qualification and full fault coverage remain open. [Evidence](docs/DISTRIBUTED_PAPER_FIXTURE.md) |

## Setup wizard and administrative commands

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| ADMIN-01 | [ ] | Resumable pair, baseline, verify and enable | Use capability checks, dry-run checks and explicit protection activation. |
| ADMIN-02 | 🟡 | Permission-scoped administrative commands | Read-only fetch was verified on both stock consoles and with permitted and denied Paper clients. Full help, setup, status, nodes, health, synchronization, replication, checkpoint, failover, failback, maintenance, pruning, diagnostics, incidents, compatibility, configuration and version command coverage remains open. [Fetch](README.md#fetch-command) |

## Monitoring, diagnostics and Discord notifications

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| OBS-01 | 🟡 | Correlated logs and metrics | Fetch and startup logs report live local version, runtime, uptime and player metrics where applicable. Cluster telemetry, correlations, backlog, disk and stage-specific durations remain open. [Fetch](README.md#fetch-command) |
| OBS-02 | [ ] | Alerts and incident workflow | Publish console/in-game notification, optional Discord, threshold breaches, outcome updates and redacted exports. |

## Administrative dashboard

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| DASH-01 | [ ] | Authenticated embedded cluster dashboard | Show readiness, incidents, metrics, synchronization, role changes and operator controls with restricted access. |

## Security and authentication

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| SEC-01 | [ ] | Secure pairing and deployable peer identity | Short-lived one-time bootstrap, TLS trust, rotation/revocation, limits and validated database TLS. |
| SEC-02 | [ ] | Bounded input and least privilege | Constrain messages, file paths and root permissions. Protect credentials, logs, grants and dashboard sessions. |
| SEC-03 | [ ] | Security review, dependency scan and supply chain | The test client validates its CycloneDX inventory and advisory evidence from the same lockfile snapshot. Release dependency verification, notices, SBOM, advisory remediation and broader access-path qualification remain open. [Dependency evidence](docs/DEPENDENCIES.md#connected-client-dependency-qualification) |

## Third-party plugin compatibility

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| COMPAT-01 | [ ] | Integration capability and state contracts | Explicit participation for SQL/economy and asynchronous changes; gate undeclared side effects. |
| COMPAT-02 | [ ] | Compatibility certification and lifecycle isolation | Qualify declared versions and deployment artifacts, protect host settings and test upgrades. |

## Automated testing, CI/CD and chaos testing

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| TEST-01 | [x] | Reproducible packaging checks and hosted build definition | Local packaging tests passed; the workflow runs the wrapper and is defined in [CI](.github/workflows/ci.yml). |
| TEST-02 | 🟡 | Isolated JVM fault and stock Paper test fixtures | A staged standby JVM termination denied fresh admission and stale drain in both pinned Windows chest-transfer directions. The complete production crash matrix remains open. [Testing](docs/TESTING.md#replay-a-distributed-fault-schedule) |
| TEST-03 | 🟡 | Connected client and automated distributed chaos | Ordered deterministic and seeded schedules reject duplicate JSON keys. Both standby crash directions and the four-case seed-19 mix passed on native Windows. Randomized faults within one cluster remain open. [Testing](docs/TESTING.md#replay-a-distributed-fault-schedule) |
| TEST-04 | 🟡 | Scheduled qualification and release automation | Local runs retain terminal results, use verified disjoint port ranges and can reuse checksum-verified archives. Hosted qualification targets ready pull requests and integration checkpoints, with manual dispatch for milestone and release candidates. Long chaos, security and release qualification remain open. [Testing](docs/TESTING.md) |

## Documentation and deployment

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| DOC-01 | [x] | Architecture, consistency and feasibility documentation | Engineering assumptions and staged gates are documented. [Implementation plan](docs/IMPLEMENTATION_PLAN.md) |
| DOC-02 | [ ] | Production installation and upgrade guides | Provide setup, preflight, validation, failure recovery, backups, compatibility and support runbooks. |
| DOC-03 | [ ] | Production readiness and support envelope | Publish independently reproduced platform, version, failure-mode and performance qualification. |

## Commercial licensing and release preparation

| ID | Status | Requirement | Evidence or remaining work |
| --- | --- | --- | --- |
| REL-01 | [x] | Proprietary rights and distribution boundary | Original code rights and separation of dependency notices are documented. [Copyright](COPYRIGHT.md) |
| REL-02 | [ ] | Commercial licensing and distribution readiness | Pricing, offline entitlement and Java 25 tooling are investigated. Paid distribution requires clearance under Minecraft's terms and the owner's authorization. [Commercial plan](docs/COMMERCIAL_RELEASE.md) |
| REL-03 | [ ] | Signed release and upgrade qualification | Sign authorized artifacts and complete reproducibility, rollback, migration, incident and support gates. |
