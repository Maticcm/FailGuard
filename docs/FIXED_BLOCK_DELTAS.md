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

The insertion illustrates fixed-alignment limitations. The gzip row is synthetic and provides no evidence about compressed Minecraft NBT or a representative region workload. Rolling matching, content-defined chunking, logical records and real server inputs remain open.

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

The rolling method saved over 1 MiB on the one-byte insertion at higher CPU cost. The aligned and gzip inputs saved identical bytes while fixed matching used less CPU. The synthetic results support retaining a cheap fallback. Real Anvil/NBT samples and content-defined comparison remain open.
