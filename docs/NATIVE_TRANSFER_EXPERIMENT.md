# Native chest transfer experiment

The probe starts independent stock Paper 26.3 build 273 JVMs and uses a synthetic native ServerPlayer with an EmbeddedChannel. The scenario invokes the native ChestMenu quick-move path. It bypasses login, client prediction, inbound click validation, and advancement listeners in the bounded positive case. No external client connects.

The source stages a single chest and moves seven custom-named diamonds as a group, with two emeralds on the cursor. It checks amounts and the transferred name directly against both native inventories. Capture at the tick boundary uses registry-aware item codecs and native block entity NBT. It includes all slots, idle cursor and drag flags, menu ID and state ID, local slot mirrors, player selection, position/rotation/velocity raw bits, single-chest state, named block entity, source tick and fixture epoch. The worker encodes detached NBT and forces it to a new fixture file. A bounded outbound Netty handler holds two native slot messages until the source tick thread consumes the local durability receipt, then releases those exact objects in order. The capture file is not an authoritative commit marker.

The destination opens a fresh fixture and restores from that file twice. It reconstructs the equivalent single chest and checks the block state, reconstructs the synchronized remote slot mirrors, restores the exact state ID, and independently recaptures and compares the fields after each application. The tick and epoch identify the source sample. The destination does not rewind its server clock or acquire cluster authority. Active drag and connection-specific prediction history are outside the round trip.

With the normal native slot listener enabled, the withdrawal also emits a recipe-book update through advancement rewards. The negative control rejects that path before releasing packets or writing a snapshot. It also shows why the positive scenario needs an explicit bounded envelope. Production capture would have to include those side effects and prove suppression of other authoritative paths.

## Run on a disposable fixture

1. Build the production and ordinary test JARs. Run the existing Paper smoke command with EULA acceptance to create an extracted build home. Use the printed smoke directory as `nativePaperHome`.
2. Run `gradlew.bat --no-daemon :failguard-testing:nativeProbeJar -PnativePaperHome=<absolute-smoke-directory>`.
3. Run `powershell.exe -NoProfile -ExecutionPolicy Bypass -File tools/native-transfer-smoke.ps1 -ServerJar .local/paper.jar -AcceptMinecraftEula`.

## Observed measurements

Single capture per direction on the same Windows/JDK 25 host as the journal baseline. These startup samples include cold codec costs. They do not establish TPS or production P99.

| Direction | Main-thread capture | Main-thread bytes allocated | Compressed bytes | Worker encode | Worker file force |
| --- | ---: | ---: | ---: | ---: | ---: |
| Chest to player | 6.831 ms | 534,464 | 701 | 0.911 ms | 1.795 ms |
| Player to chest | 6.420 ms | 567,016 | 709 | 0.418 ms | 4.354 ms |

Both directions reached tick 1 with fixture epoch 11. The outbound trace held native menu slots 0 and 62 on withdrawal and slots 0 and 27 on deposit, with state IDs 2 and 3. Each fresh destination matched the source's supported fields on both applications. No gameplay protection is activated.


## Connected protocol trace

A pinned development client connected to two disposable loopback Paper 26.3 build 273 fixtures in separate runs. Each client opened a chest, sent a protocol quick-move click, and verified the resulting client inventory view and exact wire item components. The server independently checked item location and components. Withdrawal emitted 12 recipe-book packets and one advancement packet. Deposit emitted one advancement packet and zero recipe-book packets during the sample window. This trace exercises the ordinary client stream. Gate timing, progression-state restoration and failover remain separate tests.

With the native probe built and Node.js available, run `powershell.exe -NoProfile -ExecutionPolicy Bypass -File tools/connected-transfer-smoke.ps1 -ServerJar .local/paper.jar -AcceptMinecraftEula`. The helper installs its locked fixture dependencies without npm lifecycle scripts and verifies the pinned protocol data archive before extraction. It runs both directions using a loopback-only allowlisted synthetic identity.


## Persistent progression replay

On the exact Paper build, the detached fixture adds native advancement progress, recipe settings, known recipes and highlighted recipes to the inventory snapshot. Capture uses the native persistence codecs on the tick thread and canonicalizes recipe sets by identifier. Restore applies saved advancement criteria without awarding them again, resets connection-specific advancement caches for a fresh projection, and rebuilds criterion listeners. The destination rejects malformed recipe encoding before modifying progression. Each tested direction reproduced both native subtrees twice on a fresh Paper process. The connected trace also samples the persistent subtrees around the real click. These tests do not exercise transfer rewards issued by arbitrary datapacks or plugins, or restore over a live session.

Run python tools/paper-integration.py --accept-minecraft-eula --progression. It runs the connected client and the separate source and destination snapshot fixtures in both directions. The CI job saves the Paper logs and client observations.


## Warmed tick-thread capture

Run python tools/paper-integration.py --accept-minecraft-eula --benchmark. With 48 warmup captures and 128 samples per direction, the detached fixture captured inventory, cursor, motion, menu, chest and progression once per sampled tick. Measurements use Java thread allocation counters on Windows with Java 25.

| Direction | P50 ms | P95 ms | P99 ms | Baseline P50 allocated bytes | Current P50 allocated bytes |
| --- | ---: | ---: | ---: | ---: | ---: |
| Withdrawal | 0.830 | 1.270 | 1.667 | 326792 | 308944 |
| Deposit | 0.843 | 1.329 | 1.484 | 329032 | 311944 |

Pre-encoding the registry-aware empty item once per fixture and copying its tag into snapshots reduced median allocation by approximately 5%. Two sequential trial runs do not establish a latency improvement. These are capture-only measurements on detached players. WAN delay, end-to-end commit latency and live-server tick overhead still need measurement.
