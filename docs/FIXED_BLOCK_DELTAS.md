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
