# Compatibility matrix

| Environment or behavior | Status | Evidence |
| --- | --- | --- |
| Paper 26.3 build 273, Java 25 | Verified startup on Windows x64 | Stock server loaded FailGuard |
| Velocity 4.3.1 build 45, Java 25 | Verified stock runtime on Windows and Ubuntu WSL | Protected startup checks the actual running JAR's SHA-256. A same-version archive with a single changed ZIP metadata byte cannot obtain boot custody or route a client. [Fixture](DISTRIBUTED_PAPER_FIXTURE.md) |
| Fetch diagnostics on the pinned stock builds | Supported local diagnostics | Paper chat and console, Velocity console, and the shared Adventure layout. The [smoke suite](TESTING.md#fetch-diagnostics) verifies practical command coverage. |
| Paper 26.3 build 273, single chest, synthetic player | Experimental round trip | Both quick-move directions, fresh destination, two applies per snapshot |
| Idle cursor and menu state ID, local slot mirrors | Experimental round trip | Native NBT comparison and synchronized remote slot content checks |
| Advancement/recipe slot listener | Ineligible for this fixture | Native listener emits additional recipe-book effects which the gate rejects |
| Connected client, Paper 26.3 build 273 | Experimental single-server trace | Both inbound quick-move directions conserved items with components and emitted observed progression updates |
| Active drag, arbitrary containers and plugin side effects | Unqualified | Require broader state closure and activation tests |
| Paper 26.3 build 273 and Velocity 4.3.1 build 45, bounded distributed transfer | Experimental connected-client recovery | Tick-end capture records the original Paper tick for the scoped chest operation. Signed release, route closure and readiness, abrupt process loss, stalls, one-way link cuts, MariaDB process restarts, same-host proxy succession and read-only reconnect are exercised by the pinned fixture. |
| Paper 26.3 build 273, connected quick-move input authorization | Experimental single action | Native decoded input matches one menu revision and arms output on the connection event loop. The recovered connection refuses another quick-move. The tested cursor is empty. |
| Distributed epoch and release fence, strict tick protection | Unqualified | Production adapters, health detection beyond an established socket, writable recovery and broader state remain open. |
| Other Paper builds, operating systems and architectures | Unqualified | Adapter is deliberately pinned |

The experiment stays in its own artifact. No compatibility decision permits strict activation today.


The standalone transport and commit fixture passed with TLS 1.3, Ed25519 receipts and MariaDB 11.8.6 on Windows. The experiment does not run inside the Paper or Velocity entry points.


Paper 26.3 build 273 detached progression snapshots use the native advancement and recipe codecs and were replayed twice per tested transfer. Session-local advancement projection is rebuilt. Live reconnect behavior, arbitrary plugin/datapack rewards and fenced packet release remain unqualified.


The two-process crash fixture uses stock Paper 26.3 build 273 and the pinned 26.3 connected client. Its standby stages native login state before first inventory projection. It uses a read-only recovery connection and supervisor-confirmed termination of the primary.

The distributed stale-owner control tests SQL fencing against a live stock Paper primary with a connected client and its packet batch held. The stock Velocity fixture verifies route-level revocation and signed release for its one admitted player.

The baseline rollback cases restore the pre-click version of the same single-chest fixture after a prepared transfer is interrupted. The returning client uses a fresh menu session with the committed contents and cursor.

Stock Velocity 4.3.1 build 45 and the pinned Paper build work with the test-only modern-forwarding fixture. It closes the old frontend socket, waits for committed-state recovery and accepts a fresh connection through the same proxy. The experiment is isolated from both production artifacts.

The ordered and partial drain cases use this same version pair and one connected test account. The client can observe the committed transfer, or just its first slot packet before primary death, and verify the full committed state on reconnect. Continued protected writes on the recovered backend remain unqualified.

The pinned fixture also verifies authenticated standby routing without a test readiness signal. A real login during the staged but unpublished state is refused. Paper publishes readiness after native checkpoint readback and verifies it again before admission.
