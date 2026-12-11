# Speculative chunk prefetch experiment

The storage module plans optional fetches from known destinations and recent chunk motion. Motion extrapolation requires two consecutive steps in the same direction and world/dimension. Stationary, jumping, reversing and overflowing coordinates produce no motion forecast. Only source-provided available identities are considered.

The planner compares resident and in-flight content by exact identity, retains useful in-flight work, and cancels outdated identities and obsolete forecasts. Jobs, memory, disk and transfer bytes have separate limits. New work can start after cancellations release their capacity. Required work waiting pauses speculative planning and requests cancellation of its in-flight work. Execution and actual enforcement belong to the runtime scheduler. The prototype carries no readiness or authority signal.

## Verification and synthetic traces

```bash
./gradlew --no-daemon :failguard-storage:test --warning-mode fail
java -cp failguard-storage/build/classes/java/main:failguard-storage/build/classes/java/test com.maticcm.failguard.storage.world.ChunkPrefetchBenchmark
```

On Zorin OS 18.2 with JDK 25, three tests exercised direction, known destinations, stale identities, mandatory-work suppression, separate capacity budgets and coordinate limits. The manual trace starts each next-visit sample with an empty one-step cache, one 4 KiB fetch slot and known candidate sizes. It measures forecast hits, not a persistent cache or recovery time.

| Trace | Next visits | Forecasts | Hits | Wasted bytes |
| --- | ---: | ---: | ---: | ---: |
| Straight | 97 | 97 | 97 | 0 |
| Zigzag | 97 | 0 | 0 | 0 |
| Mostly straight | 97 | 89 | 85 | 16,384 |

An earlier one-step direction predictor forecast all 98 zigzag steps and missed all of them. The two-step confidence rule skipped that speculative traffic in the repeated zigzag fixture. Live hit rate, cancellation behavior at the transport, standby disk usage and recovery benefit remain open.
