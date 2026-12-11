# Technical feasibility

Research checked 2026-12-09. API contracts below are documentary evidence. FailGuard demonstrations require checked-in reproducers and observed output. The first candidate is Paper 26.3 build 273, because its exact API is published. Java 25 is required for 26.1 onward. Paper upstream also references 26.4; newest stable, exact Velocity runtime and site-specific compatibility require download API/build validation.

| Requirement | Classification | Evidence or open gate |
| --- | --- | --- |
| Tick start/end notification | Demonstrated feasible | Documented Paper lifecycle API; full event ordering still needs a fixture |
| Thread-safe block snapshots | Demonstrated feasible | Paper API's explicit ChunkSnapshot contract |
| Proxy route closure and fresh reconnect | Demonstrated feasible | Stock Velocity fixture closes the former frontend, guards against direct login and admits the recovered read-only backend |
| Capture arbitrary mutations via Bukkit events | Not currently achievable under the existing constraints | No universal transaction/change stream; direct internal writes and async plugin operations can bypass events |
| Native player, block-entity and entity persistence | Requires version-specific Minecraft internals | Native serialization must be compared to runtime state; player save alone cannot include menu/cursor transaction closure |
| Scheduled ticks, RNG, AI, POI, entity and chunk lifecycle exact restore | Requires version-specific Minecraft internals | Walk exact mapped code and compare restored state and next-tick behavior |
| All authoritative packet gating | Requires experimental research | Enumerate handshake/control/gameplay paths, bypasses, batching and queue drainage; observe raw clients |
| Stop arbitrary simulation and co-resident plugin effects on ownership loss | Not currently achievable under the existing constraints | Stock lifecycle contract lacks complete sandboxing and same-process plugins have independent capabilities |
| Arbitrary external SQL/economy writes | Requires third-party plugin cooperation | Explicit same-transaction participant or equivalent proven protocol |
| Atomic stock plugin recovery for arbitrary gameplay and plugins | Not currently achievable under the existing constraints | Complete capture, activation barrier, and arbitrary side-effect coordination are missing |
| Supervised committed single-chest transfer and recovery | Demonstrated feasible | The pinned fixture verifies both transfer directions with a real protocol client, authenticated durable prepare, a fenced SQL commit and abrupt termination |
| Runtime serving authorization for a supported operation | Requires experimental research | Bind admission, release and revocation to the epoch across partitions and coordinator failures |
| Non-simulating hot standby | Requires experimental research | Test isolation, scheduler, chunk readiness and activation lifecycle |
| MariaDB leases, fencing, commit markers | Demonstrated feasible | Real MariaDB tests cover acquisition races and ambiguous responses. The gameplay fixture rejects a stale commit from a live Paper process |
| Forced journal and signed prepare receipts | Demonstrated feasible | The tested process-failure cases reconcile exact receipt identities with the SQL head. Platform power-loss qualification remains open |
| General resumable transfers and long-term journal retention | Likely feasible but not yet demonstrated | Qualify incremental transfer, compaction and checkpoint retention |
| Secure pairing, configuration, commands, dashboard and diagnostics | Likely feasible but not yet demonstrated | Test least privilege and normal operating paths |
| Stable operational file mirroring, manifests, priorities | Likely feasible but not yet demonstrated | Verify revisions, filesystem safety, fairness and resume |
| Chunk-aware checkpointing and safe live activation | Requires experimental research | Native storage spans several namespaces and asynchronous tasks |
| General terrain regeneration equivalence | Unknown | Any uncertainty means retention |
| Automated failover, reverse sync and maintenance | Likely feasible but not yet demonstrated | Depends on qualified recoverable state and route readiness |
| Embedded waiting lobby with intact client session | Requires experimental research | Validate protocol states and upstream support; safe reconnect is available as fallback design |
| Exact recovery for incompatible server upgrades | Not currently achievable under the existing constraints | Separate explicit migration required |
| WAN TPS/MSPT, RTO, world-size scaling and hardware durability | Unknown | Benchmark gated path and qualify platform/storage failure classes |

## Evidence and open research

- Paper documents Java versions, immutable API version coordinates and paperweight, with Mojang-mapped runtime semantics changing across branches. Use no reflection or internals in foundation code. Source review at the exact build still needs the generated mapped dev bundle. [Runtime](https://docs.papermc.io/paper/getting-started/) · [Dependencies](https://docs.papermc.io/paper/dev/project-setup/) · [Paperweight](https://docs.papermc.io/paper/dev/userdev/)
- Tick end reports boundary/timing, and the block snapshot contract covers a static chunk-of-blocks view. Neither declares commit hooks. Examine MinecraftServer, ServerLevel, LevelTicks, player and container menu code, Connection, player/entity codecs, serialized chunks and Moonrise region-storage paths. Record save/load ordering, asynchronous completions and packet send sites at exact build; inspect Anvil terrain/entity/POI layout and sidecar formats before designing readers. [Tick API](https://jd.papermc.io/paper/26.3/com/destroystokyo/paper/event/server/ServerTickEndEvent.html) · [Chunk API](https://jd.papermc.io/paper/26.3/org/bukkit/ChunkSnapshot.html) · [Paper source](https://github.com/PaperMC/Paper) · [World generation patch](https://github.com/PaperMC/Paper/blob/main/paper-server/patches/sources/net/minecraft/server/level/WorldGenRegion.java.patch)
- Paper's config describes asynchronous unload/save and optional region flush. Do not equate file synchronization, player save, packet observation or event cancellation to atomic rollback. Test redstone, random/scheduled ticks, direct setBlock, cursor/shift-click, mob passengers and restore-time simulation independently. [Paper world config](https://github.com/PaperMC/docs/blob/main/src/config/paper/paper-world-defaults.yml)
- Velocity waits for the preconnect event, and modern forwarding authenticates identity separately from FailGuard authority. Investigate kick path and backend replacement for each client protocol state. PacketEvents and MCProtocolLib are candidates for isolated probes, subject to exact support and license audit. [Preconnect](https://jd.papermc.io/velocity/3.4.0/com/velocitypowered/api/event/player/ServerPreConnectEvent.html) · [Forwarding](https://docs.papermc.io/velocity/player-information-forwarding/) · [Velocity source/license](https://github.com/PaperMC/Velocity)
- MariaDB redo durability is configuration-dependent. Verify InnoDB flush settings, possible binary logging, storage semantics and authoritative-writer failover assumptions. JDBC ambiguous commits need identity-based readback. Prototype row locking before assuming safety across connection loss. [Redo log](https://mariadb.com/docs/server/server-usage/storage-engines/innodb/innodb-redo-log) · [Connector/J lifecycle](https://mariadb.com/wp-content/uploads/2025/10/mariadb-engineering-policies-v4-30_2529.pdf)
- Qualify bounded executor and Java memory publication paths; compare virtual threads to dedicated workers, JSSE to Netty, full immutable extents to chunk-addressed deduplication, and SHA-256 to BLAKE3. Verify Zstandard fallback on all target architectures. Each choice needs upstream release, provenance, security and license review. [Virtual threads](https://openjdk.org/jeps/444) · [Netty](https://github.com/netty/netty) · [BLAKE3](https://github.com/BLAKE3-team/BLAKE3) · [Zstandard](https://github.com/facebook/zstd) · [HikariCP](https://github.com/brettwooldridge/HikariCP)
- Gradle supports a checksummed wrapper; require Java 25-compatible Gradle. Verify both binaries, tests and cloud build commands. Review GitHub hosted runner policies and EULA before adding integration runtime execution. [Gradle compatibility](https://docs.gradle.org/current/userguide/compatibility.html) · [Wrapper](https://docs.gradle.org/current/userguide/gradle_wrapper.html) · [Minecraft EULA](https://www.minecraft.net/en-us/eula)

Exact mapped call-path verification, external plugin surveys, transport and DB fault experiments, platform-specific durability, and legal distribution review remain open. Local checkout began with an unborn branch and no tracked files. Remote inspection through the web tool was unavailable.


## Exact-build observation

Paper 26.3 build 273 (source f9a9898347343ac23a52f51fa1ac31180b560177) loaded both the foundation and isolated probe. At tick 2 a direct Block.setType change was visible without a BlockPlaceEvent. This disproves coverage by BlockPlaceEvent alone for that mutation. Velocity 4.3.1 build 45 loaded the proxy foundation and listened on loopback. Backend switching and gameplay were outside these observations.


## Native transfer follow-up

Stock Paper 26.3 build 273 round-tripped the bounded native single-chest transfer in both directions. The normal native slot listener emitted a recipe-book update, which the fixture rejected. The positive fixture isolates the menu synchronizer, uses an embedded channel, and holds slot updates until a forced local file receipt. A connected client, distributed commit, authoritative fencing and live activation remain open. See [the experiment](NATIVE_TRANSFER_EXPERIMENT.md) and [compatibility matrix](COMPATIBILITY.md).


MariaDB ownership admission and epoch monotonicity were demonstrated on the isolated 11.8.6 fixture. Acquisition raced across separate JDBC connections. The JDBC fault test injected a lost response after a real commit and resolved the outcome through serialized readback. The server-side gameplay fences and commit coordination remain unqualified.


The bounded prepare-to-commit fixture validated TLS peer trust, receipt identity, forced journal append, and authoritative reconciliation with MariaDB 11.8.6. It used loopback sockets inside a test JVM and stopped before the gameplay path. Released minecraft-protocol 1.68.0 advertised support through 26.1 on this host. A pinned 26.3 client remains an experimental dependency.


The pinned experimental 26.3 client now connects to the stock build and observes both quick-move directions. Its withdrawal sees native recipe and advancement packets in addition to the slot state. The trace has no durable commit gate and does not restore progression.

The separate distributed fixture retains the live socket output through a signed standby prepare and the fenced MariaDB decision. It restores native committed inventory and progression on a separate Paper server before a read-only reconnect. The stale-owner control verifies rejection after replacement ownership while the old client connection is still open. An independent route fence and primary packet drain still require evidence. See [the crash fixture](DISTRIBUTED_PAPER_FIXTURE.md).

The bounded native transfer also recovers a previously committed baseline after a later transfer reaches durable prepare without a SQL decision. Both checkpoints use the same stream and the second record names the first as its predecessor. This covers recovery with a nonempty committed prefix for the fixture's supported chest state.

Stock Velocity 4.3.1 build 45 can close an existing frontend route at the proxy and accept a fresh connection to a verified standby while the old Paper process remains alive. The pinned fixture uses an internal Netty channel close future because a requested disconnect alone does not establish closure. Control is local to the test supervisor. Epoch-bound production signaling and preserved proxy sessions remain open.

The isolated proxy drain test exercises the bounded chest operation's real held packets following the confirmed database decision. The independent client records the eligible effects and verifies committed state before and after a post-drain crash. In the prefix case, one held effect reaches the client and the rest of the batch is lost with the primary. The supported oracle verifies the committed state on reconnect. A race-free runtime permit exchange remains a separate safety gate.

The pinned stock Velocity process exposes a backend channel after the player connects. On build 45, connection reset can reach the player as a disconnect without a populated kick-event reason. The fixture observes that established channel before stock teardown, then uses its signed closure and standby readiness proofs to coordinate read-only reconnect. A new proxy process refuses the prior session's route. This is native fixture evidence. Automatic recovery of a restarted proxy needs its own custody and readiness proof.

Both real connected chest-transfer directions retained the prepared record and withheld gameplay effects when only the signed receipt return lane failed after force. The stock standby rejected admission after abrupt primary death because no authoritative checkpoint existed. The result covers this asymmetric replication fault. Proxy partitions and live service restoration remain open.

The tested stock Paper build exposes a connection pipeline before its decoded packet handler. One event-loop authorization can match the exact menu revision and arm outbound gating before the selected native quick-move. The connected fixture tests stale revisions and a fresh mutation attempt on the recovered read-only connection. This bounds a specific input stream. Autonomous simulation and arbitrary plugin changes have a separate coverage gate.

Ambient gameplay can fill a whole-connection output hold even during a single waiting transaction. The first hosted receipt-loss case reached the former 1,024-object cap and disconnected with effects held. A local diagnostic run observed hundreds of entity packets during the timeout. The deterministic fault fixture isolates that timeout in a flat biome without natural mob spawns. The current connected hold queues detached encoded data under both count and byte limits. Production egress needs representative load qualification and coverage of the full authoritative effect boundary.

In the pinned proxy fixture, separate database sample ages distinguish a parked tick thread from a suspended JVM with an open route. The whole-JVM case locks the SQL ownership row and lets the database expire that idle session. The proxy closes the frontend using committed telemetry and waits for its closure to be durable. The old primary rejects its authorized drain after the new epoch is active. A bounded round trip on the actual backend socket also detects cuts in either direction at the held release boundary. Production timeout settings, other link combinations and broader stall timing still require qualification.

Connected database-loss trials cut the proxy's MariaDB path and, in a separate case, cut all three participant paths. A later fixture abruptly stopped MariaDB itself and restarted it on the same data directory. New clients were refused during each outage. Once connectivity resumed, the same proxy recorded verified closure and admitted only the standby's reconciled read-only checkpoint. After a confirmed decision or a withheld COMMIT response, the committed transfer recovered. When a transaction inserted its marker but never invoked COMMIT, InnoDB rolled it back and the earlier checkpoint recovered. Storage failure and proxy restart before closure publication remain open.

The restart fixtures combine an exclusive local file lock with MariaDB's signed boot chain. The serving-proxy crash cases verified read-only recovery before release and after exactly one committed packet passed through the old proxy, with the original Paper JVM still alive. The staged-recovery controls also refused admission for altered player data. Repeated restarts in one incident and cross-host custody remain open. [Connected fixture](DISTRIBUTED_PAPER_FIXTURE.md#local-evidence)
