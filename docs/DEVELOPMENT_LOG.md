# Development log

## 2026-12-09

- M0: Recorded architecture, feasibility, risks and milestones before implementation. Planning commit `0f207c8`.
- M1: Set up Java 25 and Gradle 9.2.1, checked the Gradle distribution checksum, and generated the wrapper. Pinned Paper API 26.3 build 273 and Velocity API 4.3.1 based on upstream metadata. The first build exposed a missing Brigadier repository allowlist entry, which was corrected.
- M2: Added an isolated tick-end fixture that compares a direct block change with the absence of a player block-placement event. The probe passed at tick 2 on Paper 26.3 build 273. It observed one direct block change without an associated BlockPlaceEvent.


- Verification: the wrapper clean build passed with two packaging tests and zero failures or skips. Both stock runtimes started in isolated loopback fixtures and loaded the plugins. Velocity 4.3.1 build 45 emitted an upstream Unsafe deprecation warning. The CI workflow is configured. No hosted run, cluster fault tests or performance measurements were observed.


- Follow-up: moved Paper descriptor version access to Gradle configuration time. The offline clean build passed with --warning-mode fail. GitHub accepted remote discovery but the remote has no HEAD and push requires authenticated GitHub write access. No push or pull request was completed.


- M3: Added the bounded BLAKE3 tick journal and worker. Six storage tests passed, including three abruptly terminated child JVMs, every partial terminal-frame cut, seeded item conservation, idempotency, ordering, fencing and backpressure. Recorded the local codec and force benchmark in JOURNAL.md.


- M2: Ran the native transfer experiment on fresh stock Paper processes for both directions and verified two destination applications each. The embedded gate held two native slot messages through a forced file write. A negative fixture with the normal slot listener rejected ClientboundRecipeBookAddPacket before release. Recorded cold capture times, allocations and force timing in NATIVE_TRANSFER_EXPERIMENT.md. A live client and full operation closure are still open.


- M4: Implemented JDBC ownership acquisition, fenced renewal and serialized readback with an InnoDB ownership table. Two integration tests passed on MariaDB 11.8.6 with Connector/J 3.5.7. They exercised a real acquisition race, expiry, stale epochs and an injected post-commit response failure. Commit-marker coordination and distributed serving fences remain open.


- Published the public roadmap and generated progress validation. GitHub Actions run 48274364774 passed for roadmap commit 2b2149d.
- Connected bounded TLS 1.3 prepare to the local standby journal and fenced MariaDB marker. Three MariaDB tests passed, including an interrupted request, wrong mutation receipt, lost commit response, and reconciled replay. The real-client storage and egress chain remains open.


- M2: Ran connected quick-move in both directions on stock Paper using the separate pinned 26.3 protocol client. Server-side and client-side item oracles passed. Withdrawal emitted 12 recipe-book and one advancement update, and deposit emitted one advancement update. This fixture traces ordinary packets without asserting distributed recovery.


- Added the portable Paper integration runner and expanded hosted CI with real MariaDB and connected Paper jobs, plus short-retention evidence uploads. The new Python runner passed both transfer directions on Windows with the pinned Paper JAR. Hosted Linux evidence is pending.


- Linux hosted CI run 48276489715 passed the expanded Gradle, MariaDB and connected Paper jobs. The three evidence archives were published.
- Detached progression replay passed on separate stock Paper processes for both directions, twice per destination, including malformed recipe rejection. Native recipe iteration order differed across JVMs; normalizing sets by identifier fixed snapshot comparison. Live recovery and packet gating remain open.


- MariaDB integration now verifies detached recovery when the primary commit response is lost, committed replay repeats, a standby lacks the head, or a candidate has a divergent payload at the right tick. A replacement owner also aborts an older uncommitted prepare and rejects the stale owner. Four integration tests and the local Gradle build passed.


- Hosted progression and reconciliation CI run 48277548493 passed all three jobs. The warmed Paper fixture benchmark measured 128 captures per direction. Reusing the native empty-item encoding reduced median allocation by about 5%. Capture latency stayed around 0.83 to 0.84 ms at P50 and 1.48 to 1.67 ms at P99 in the optimized trials.


- Integrated the live chest click with a bounded Paper connection hold, signed standby TLS prepare, fenced MariaDB decision, and second-Paper replay. Native player, advancement and container state is staged before the standby accepts a login. Both committed directions passed the first-inventory and recovered-menu client checks. The supervisor uses actual process death as the independent fence in these cases. Normal primary packet drain, general serving fences and write-enabled recovery are still open.


- Executed all six two-Paper crash cases with the disposable MariaDB launcher and a connected protocol client. Both directions passed at before-prepare, after-prepare and after-commit boundaries. Before-commit cases refused standby admission. The ordinary Gradle build also passed.


- Extended the distributed matrix to death after journal force before receipt and death while the application awaits the result of an already-executed SQL COMMIT. Both directions passed at both cut points. A withdrawal with an encrypted TCP relay injecting 40 ms per direction passed with 571 ms input-to-commit and 15.52 s kill-to-verification.
- The initial hosted fixture run 48295972833 failed to fetch Paper and Velocity Maven metadata with HTTP 502. Retried the failed jobs and added bounded retries for Paper repository gateway errors. The portable Gradle wrapper passed the local build.

- The live stale-owner control passed for withdrawal and deposit. The first attempts lost the client connection before the SQL result. A larger bounded fixture hold with explicit overflow diagnostics and a short test-only renewal kept the client connected through the rejection. The departing owner used the exact signed receipt and MariaDB rejected both stale attempts. The client saw no inventory or progression effects while held. The standby declined admission with no committed checkpoint. Verified with `powershell.exe -NoProfile -ExecutionPolicy Bypass -File tools/mariadb-ownership-smoke.ps1 -MariaDbHome .local/mariadb/mariadb-11.8.6-winx64 -Distributed -AcceptMinecraftEula -Boundary stale-owner`. Denial verification took 1.08 s and 1.09 s after the kill. The lease transfer happened before the kill in these controls.

- Hosted Linux run 48296832708 passed all three jobs. It exercised the first ten distributed crash cases and published the build, MariaDB and connected Paper evidence archives.
- `./gradlew.bat --no-daemon clean build --warning-mode fail` passed with six storage and two packaging tests and zero failures or skips. It generated both plugin JARs. The MariaDB launcher with `-Distributed -AcceptMinecraftEula -Boundary baseline-rollback` passed on both transfer directions. After abruptly killing the primary with a later prepare still uncommitted, the protocol client verified the starting item components and exact inventory and chest counts. The server independently checked native slots, cursor and progression. Time from kill to verification was 12.94 s for withdrawal and 13.37 s for deposit.

- Stock Velocity 4.3.1 build 45 passed the proxy route revocation fixture in both directions. The first launch exposed stale defaults in the disposable Velocity configuration. Pinning the configuration version and providing an empty forced-host table corrected startup. With `powershell.exe -NoProfile -ExecutionPolicy Bypass -File tools/mariadb-ownership-smoke.ps1 -MariaDbHome .local/mariadb/mariadb-11.8.6-winx64 -Distributed -AcceptMinecraftEula -ProxyFence`, the old frontend closed, direct login to the former primary was rejected by modern forwarding, and a fresh client connection through the same proxy independently verified recovered state while the original Paper process stayed alive. Both trials took 13.61 s after route closure. Added the same command path to Linux CI and inspected both JARs to confirm that the proxy probe classes are confined to the fixture artifact.

- Hosted run 48301396196 passed the connected Paper, distributed crash and stock Velocity route revocation steps, plus the build and MariaDB jobs. Added `-ProxyDrain` to the Windows fixture command and ran all six proxy cases. Both full and prefix drains passed for both directions. The client saw one slot packet before each mid-drain crash and verified the whole committed transfer after reconnect. The four drain-case recovery samples ranged from 13.21 s to 13.55 s. CI now runs the Paper and Velocity suites in separate matrix lanes with distinct evidence archives.

- Reused the primary drain's ownership check for a delayed-drain control. A live former primary attempted to drain an already committed batch after the proxy closed its route and the standby acquired epoch 2. Both directions rejected epoch 1, verified the closed old backend connection and recovered through Velocity. The Windows `-Distributed -AcceptMinecraftEula -ProxyFence` run compiled the fixture and passed both cases in 14.07 s and 14.01 s from route revocation to client verification.

- The Windows MariaDB launcher with `-Distributed -AcceptMinecraftEula -Boundary @('before-durability','interrupted-prepare')` passed four inbound fault cases. Each complete-but-unpersisted request or TLS frame with a truncated body left the standby journal without a gameplay record. Both primaries were abruptly killed after the checked boundary, and independent clients verified denied admission. The observed deny checks took 10.86–10.89 s from kill. These cases join the default Linux Paper matrix.

- Added signed proxy closure receipts and `V003__route_closures.sql`. New conditional ownership acquisition checks the signed stream, previous owner and proxy session while holding the same MariaDB row lock used for lease changes. The Windows `tools/mariadb-ownership-smoke.ps1` launcher ran six real MariaDB integration tests with zero failures or skips. It verified that neither lease expiry alone nor a closure with a current lease permits guarded acquisition. Proof publication is idempotent and can be verified after an ambiguous response.

- Connected stock Velocity's frontend close to signed MariaDB proof publication. The Paper standby now verifies the proof and acquires through the guarded transaction without a test marker authorizing ownership. Exact proof readback remains available after turnover. The six MariaDB tests passed again and `-Distributed -AcceptMinecraftEula -ProxyFence` verified both live-primary reconnect cases in 14.10 s and 13.72 s after observed route revocation. Test commands still initiate route closure and declare readiness for routing.

- The Windows launcher with `-Distributed -AcceptMinecraftEula -ProxyFence -ProxyDrain -Direction withdrawal -TransportDelayMs 40` passed live revocation, full drain and partial drain with signed promotion. Commit latency was 567–630 ms and the three read-only recoveries verified in 12.47–13.29 s. These are loopback relay measurements with configured delay. They do not establish geographic WAN performance or production tick overhead.

- `./gradlew.bat --no-daemon clean build --warning-mode fail` passed on the signed-promotion commit, with six storage tests and two packaging tests. The build regenerated both plugin JARs.

- Verified hosted run 48371892917 passed all four jobs at `f831420`. Added `V004__route_readiness.sql` and ran `tools/mariadb-ownership-smoke.ps1` against local MariaDB 11.8.6. Eight tests passed. The new cases reject missing readiness, altered recovery bytes, a different proxy session, a wrong signing key, an expired lease and an advanced head. Exact readback resolves a simulated lost publication response. Paper and Velocity integration follows in the connected fixture.

- Added `V005__release_permits.sql` and a signed exact-head permit guarded by the ownership lock. The MariaDB 11.8.6 launcher passed nine tests. The release case rejects a durable prepare that lacks a commit, altered payload, a different proxy session, a wrong signing key and a closed route with a live SQL lease. Exact permit readback resolves an ambiguous publication outcome. The connected fixture still needs to issue and consume the permit.

- Researched the commercial release path during connected testing. A synthetic Java 25 JAR processed by ProGuard 7.8.2 ran with full JVM verification. The bundled parser in Skidfuscator Community 2.0.11 rejected the same major-version-69 class. The [commercial release plan](COMMERCIAL_RELEASE.md) records product-level verification still needed and the Minecraft EULA issue requiring clearance before paid distribution.

- Connected signed readiness to Paper staging and stock Velocity route admission. The two early negative-test runs exposed a Velocity socket reset and the default same-IP login rate limit. The disposable fixture now cross-checks the proxy's actual denial with the client's failure to reach gameplay and disables only its local login rate limit. The Windows launcher with `-Distributed -AcceptMinecraftEula -ProxyFence -ProxyDrain` passed all six cases. Withdrawal and deposit with an unpublished readiness probe verified recovered state in 14.67 s and 14.90 s after route closure. The four crash recoveries verified in 12.96–13.23 s. These results cover read-only reconnection.

- Replaced the test release marker with Velocity-issued release permits. All six cases passed with the Windows launcher and `-Distributed -AcceptMinecraftEula -ProxyFence -ProxyDrain`. In four successful drains the first client gameplay effect arrived 2–24 ms after Paper verified the permit, measured at both processes on the same host. The full and partial drain crash cases verified read-only recovery in 12.97–13.57 s. Signed closure establishes the actual old-route fence. The supervisor still requests revocation in these cases.

- Closed the primary route on loss of its established backend channel. The initial kick-event attempt timed out after an actual TCP reset because pinned Velocity did not supply the expected backend reason. With the channel observer, `powershell.exe -NoProfile -ExecutionPolicy Bypass -File tools/mariadb-ownership-smoke.ps1 -MariaDbHome .local/mariadb/mariadb-11.8.6-winx64 -Distributed -AcceptMinecraftEula -ProxyFence -ProxyDrain` passed all six cases on stock servers. The four abrupt primary kills closed the route autonomously and verified read-only recovery in 13.02–13.29 s. A replacement Velocity JVM independently refused admission in both live revocation cases. Hosted CI now retains the replacement process logs.

- Added the official interlocking-cube SVG to both plugin JARs, asynchronous permission-scoped fetch diagnostics and a paced console boot banner. The first smoke attempt found that the Windows Paper log replaced block glyphs. The console logo uses ASCII shading and the stock chat font uses equal-width art cells. The Velocity log oracle strips terminal color codes before checking columns. `gradlew.bat --no-daemon build --warning-mode fail` passed five rendering tests, three packaging tests and six journal tests. `python tools/paper-integration.py --accept-minecraft-eula --fetch --paper-jar .local/paper.jar --velocity-jar .local/velocity.jar` observed both consoles, ordered boot output, an unauthorized guest and an authorized Paper client. The client verified tab completion, the alias, both exact violet colors and the live online count. Hosted run 48381476799 passed all four jobs for the preceding M6 revision.

- Verified a one-way loss of the real TLS durability receipt after standby force. `powershell.exe -NoProfile -ExecutionPolicy Bypass -File tools/mariadb-ownership-smoke.ps1 -MariaDbHome .local/mariadb/mariadb-11.8.6-winx64 -Distributed -AcceptMinecraftEula -Boundary receipt-return-partition` passed with withdrawal and deposit. The relay observed dropped return traffic, Paper timed out with the client still connected and the client saw no transfer effects. After abrupt kill, refusal took 5.89 s and 6.07 s. The default Paper matrix runs both controls. Connected capture was moved to the shorter proxy CI lane to preserve margin under the 15-minute deadline.

- Strengthened both live proxy revocation controls. Velocity issued a valid signed permit and Paper verified it before the test held the packet drain. After Velocity closed the actual frontend and the standby acquired epoch 2, the old Paper process rejected the permit under the current authority check and verified that its old backend channel was closed. The independent clients saw no premature effects and recovered the committed images in 15.07 s and 14.93 s after route revocation. These were read-only reconnects on the pinned stock builds.

- Armed the output hold in the pinned Paper Netty pipeline before dispatching the one authorized quick-move. The connected client sends a stale revision first and attempts another quick-move on read-only recovery. The Windows launcher with `-Distributed -AcceptMinecraftEula -Boundary after-commit` passed both directions. `-Distributed -AcceptMinecraftEula -ProxyFence -ProxyDrain` passed all six cases with separate offered and closed rejection checks. Withdrawal baseline rollback and receipt-return loss also passed with the new input boundary.

- Hosted [run 48516179352](https://github.com/Maticcm/FailGuard/actions/runs/48516179352) at `796343d` passed the build, MariaDB and proxy lane, including the shipped fetch smoke. The Paper lane failed at the one-way receipt test after nine withdrawal cases completed. The logged cause was exhaustion of the 1,024-object output hold before the expected receipt timeout. The client saw a safe disconnect with the transfer effects held. The same receipt-loss test completes on Windows. The next verification increment addresses the bounded fixture budget and records packet mix.

- Diagnosed the receipt-loss hold pressure with per-type packet counts. The diagnostic workload held 522 objects for withdrawal and 146 for deposit, including entity movement. A flat fixture biome without ambient mob spawns held 92 and 77 objects in the corresponding trials under the 1,024-object cap. `powershell.exe -NoProfile -ExecutionPolicy Bypass -File tools/mariadb-ownership-smoke.ps1 -MariaDbHome .local/mariadb/mariadb-11.8.6-winx64 -Distributed -AcceptMinecraftEula -Boundary receipt-return-partition` passed both directions with live clients, then independently verified refusal in 5.99 s and 6.04 s after kill. The hosted confirmation is pending.

- Instrumented the live capture and transaction phases. The Windows launcher with `-Distributed -AcceptMinecraftEula -Direction withdrawal -Boundary after-commit -TransportDelayMs 0` and `-TransportDelayMs 40` recovered the committed snapshot in both trials. The observed input-to-commit times were 256 ms and 674 ms. Cold capture took 22.87 ms and 31.59 ms, with 2.41 MB and 2.42 MB allocated on the tick thread. The [benchmarks](BENCHMARKS.md) record the phase measurements, host and limits of the sample.

- Kept active branch CI runs eligible to finish while newer commits are pushed. GitHub retains a single pending run per ref, replacing it with a newer pending revision when needed. Pull request workflows can still cancel superseded work. Several earlier branch runs lost their long Paper fault lane to cancellation before it could report a result.

- Prepared fixed fixture TLS credentials before primary readiness. A repeat with `-Distributed -AcceptMinecraftEula -Direction withdrawal -Boundary after-commit` reached a confirmed SQL decision in 181 ms on loopback and 421 ms with `-TransportDelayMs 40`. Both runs verified exact read-only recovery after primary kill. Credential lookup was 28 and 26 microseconds on the worker. The connected signed-release suite with delay is running separately. The workflow queue also showed run 48520246632 pending while run 48519937350 stayed active.

- Buffered the authenticated prepare request and receipt writes. The Windows MariaDB launcher passed nine tests, including the authenticated prepare-to-commit fixture. The three withdrawal proxy cases with `-ProxyFence -ProxyDrain -TransportDelayMs 40` passed both before and after the change. Receipt loss and truncated authenticated prepare also passed with the buffered protocol. The [benchmarks](BENCHMARKS.md) record overlapping commit timings and the client's observed permit-to-effect intervals.
