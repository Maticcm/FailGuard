# Fixed-block delta experiment

The bounded Java prototype indexes BLAKE3 digests of aligned base blocks and compares them with aligned target blocks. Matching blocks create copy operations, including blocks moved to another aligned position. Changed blocks become literals. The planner abandons a delta once its estimated size cannot meet the minimum savings. Applying a delta checks the exact full base digest before allocation and rejects invalid range or length. It returns reconstructed bytes only after checking the exact target digest.

The prototype operates on in-memory extents of at most 4 MiB. Its byte counts assume one hypothetical fixed-width framing. No negotiated transfer encoding uses the prototype. Content-defined chunking and rolling checksums are candidates for shifted content. Logical records are viable only where a validated native parser and exact canonical representation preserve semantics. Full extent transfer remains the baseline and fallback.

## Verification and measurements

```bash
./gradlew --no-daemon :failguard-storage:test --warning-mode fail
delta_bcprov=$(rg --files --hidden ~/.gradle/caches/modules-2/files-2.1/org.bouncycastle/bcprov-jdk18on/1.87 -g '*.jar' | head -1)
java -Xms64m -Xmx128m -cp "failguard-storage/build/classes/java/main:failguard-storage/build/classes/java/test:$delta_bcprov" com.maticcm.failguard.storage.transfer.FixedBlockDeltaBenchmark
```

On Zorin OS 18.2 with JDK 25 and an i7-5500U, tests verified exact base and target refusal, bounds, reordering and duplication, and fallback on shifted and incomparable bytes. The manual probe used 4 KiB blocks, a 1 KiB minimum savings threshold, three warmups and seven samples. Rows show median times and heap allocation. The independent verification compared whole output arrays.

| Seeded fixture | Full bytes | Selected bytes | Generation | Application | CPU | Allocated |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Four edits in separate blocks | 1,048,576 | 18,752 | 14.845 ms | 7.630 ms | 23.050 ms | 1,752,648 B |
| One-byte insertion | 1,048,577 | 1,048,577 | 7.729 ms | 0.262 ms | 8.007 ms | 3,613,160 B |
| Gzip of the four-edit fixture | 1,048,914 | 264,615 | 15.485 ms | 7.533 ms | 23.072 ms | 2,231,808 B |

The insertion illustrates fixed-alignment limitations. The gzip row uses synthetic bytes. The following sections report rolling matching and a native comparison.

## Rolling-window comparison

The rolling prototype matches target windows against aligned base blocks using a 32-bit rolling checksum as a prefilter. Strong BLAKE3, exact bytes and full base and target digests govern reconstruction. The operation count, scanned extent and strong-probe budget are bounded. Poor savings or an exhausted probe budget selects the full extent. No network format adopts this experiment.

The same benchmark command reran both algorithms. Storage tests passed the shifted-data, distinct-content, wrong-base and deliberately colliding weak-checksum controls. These are medians across the same seven samples.

| Fixture | Method | Selected bytes | Generation | Application | CPU | Allocated |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Four aligned edits | Fixed | 18,752 | 15.487 ms | 7.418 ms | 23.181 ms | 1,752,648 B |
| Four aligned edits | Rolling | 18,752 | 22.107 ms | 8.910 ms | 29.482 ms | 2,044,072 B |
| One-byte insertion | Fixed | 1,048,577 | 7.895 ms | 0.337 ms | 8.296 ms | 3,596,776 B |
| One-byte insertion | Rolling | 2,390 | 17.243 ms | 7.169 ms | 24.818 ms | 1,746,512 B |
| Gzip of four edits | Fixed | 264,615 | 14.447 ms | 7.416 ms | 21.683 ms | 2,231,808 B |
| Gzip of four edits | Rolling | 264,615 | 19.261 ms | 7.967 ms | 27.238 ms | 6,413,456 B |

The rolling method saved over 1 MiB on the one-byte insertion at higher CPU cost. The aligned and gzip inputs saved identical bytes while fixed matching used less CPU. The synthetic results support retaining a cheap fallback. Content-defined comparison and format-specific record transfer remain open.

## Native Paper block-change sample

Generate a disposable flat world with `python3 tools/paper-integration.py --accept-minecraft-eula --direction withdrawal --output build/delta-fixture`. Copy its stopped world and loopback server settings into a fresh root with no plugins. Start the pinned Paper JAR locally, force-load Overworld chunk `[0, 0]`, run `save-all flush` and stop normally. Copy `world/dimensions/minecraft/overworld/region/r.0.0.mca` and `world/level.dat` to `base.mca` and `base.dat`. Restart the same root, execute `execute in minecraft:overworld run setblock 0 -60 0 diamond_block`, wait for the successful console result, run `save-all flush` and stop normally. Copy the same two paths to `target.mca` and `target.dat`. Run the Java command above with `base.mca target.mca base.dat target.dat` appended. Both JVMs in the measured fixture exited cleanly and logged completion of region I/O.

The region grew from 704,512 to 811,008 bytes and 196 location-table entries changed across the sample's restart and save. These observed changes include routine world persistence in addition to the requested block change. `level.dat` grew from 469 to 470 bytes. Full output equality was verified on all seven timed iterations plus three warmups.

| Region strategy | Selected bytes | Generation | Application | CPU | Allocated |
| --- | ---: | ---: | ---: | ---: | ---: |
| 512 B fixed | 130,668 | 11.634 ms | 6.819 ms | 18.452 ms | 3,338,096 B |
| 512 B rolling | 130,518 | 20.352 ms | 6.155 ms | 28.720 ms | 5,088,528 B |
| 4 KiB fixed | 811,008, full | 5.297 ms | 0.344 ms | 5.698 ms | 2,755,560 B |
| 4 KiB rolling | 811,008, full | 19.649 ms | 0.185 ms | 19.778 ms | 15,600,928 B |

For `level.dat`, each strategy used the 470-byte full fallback under the 1 KiB minimum savings threshold. Separately, the chunk codec probe compressed the full target region to 79,234 bytes at JDK zlib level 3 with 5.926 ms encode and 2.288 ms decode CPU medians. That sample favored full compressed transfer over either uncompressed 512-byte delta estimate. Delta compression, larger extents, logical record equivalence and authenticated format negotiation remain open. [Chunk codec probe](https://github.com/Maticcm/FailGuard/pull/9)
