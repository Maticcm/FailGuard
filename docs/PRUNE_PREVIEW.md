# Conservative pruning preview

The standalone evaluator produces a read-only review result. A loaded or protected chunk, or one retained by a checkpoint, stays retained. Unknown load, protection or retention status has the same outcome. The evaluator also retains chunks without an independent comparison, matching world context and matching canonical state. The world context must bind the exact seed, game build, generator configuration and datapacks.

Coverage is explicit for block state, structures, resource extraction, container and loot state, persistent entities, block entities, scheduled ticks, fluids, redstone, POI, neighbor dependencies and plugin metadata. Missing a single required dimension keeps the chunk retained. Age, visits and visual resemblance provide no equivalence evidence.

Complete caller-supplied evidence surfaces the candidate for equivalence review and estimates its logical payload bytes. Actual disk savings depend on region compaction. The evaluator has no filesystem writer, checkpoint access or deletion command. Exact-build evidence collection, protected-region administration, audit, retention, scheduled execution and restoration are open. Real equivalence must be demonstrated by independent state and generator tooling before any execution is enabled.

## Verification

On Zorin OS 18.2 with JDK 25, `./gradlew --no-daemon :failguard-storage:test --warning-mode fail` verified unknown status, absent comparisons, each omitted semantic field independently, context and state divergence, and active load, protection and retention barriers. The positive input is a synthetic review case. No world was changed.

## Protected area catalog

The standalone preview can consume administrative protection from a private revisioned catalog. Areas are bounded rectangles keyed by world identity and dimension. A protected coordinate remains retained even when the detached state comparison otherwise matches. Compare-and-replace refuses a stale protection revision. The catalog checks record identity, validity and integrity before returning a snapshot, and refuses edits on corrupt input.

`./gradlew --no-daemon :failguard-storage:test --warning-mode fail` verified durable scoped rules, negative and boundary coordinates, retained results on matching samples, stale updates and corrupt-catalog refusal. Future execution must re-read this policy under the retention and activation gates. This catalog edits protection metadata alone.
