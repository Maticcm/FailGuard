# Chunk priority and scheduling

The storage module scores observed background candidates by class. Administrative protection takes precedence, followed by terrain modifications or persistent assets, known destinations, active areas, qualified visits and background terrain. The reasons expose which observations affected the result. Proximity, qualified recent visits and important neighbors indicate activity. Short crossings contribute no dwell weight regardless of their count. A configured minimum qualifying visit duration and recency window keep the inputs explicit.

The pure batch selector takes a bounded list of required jobs in authority-provided order and a separate list of unique background candidates. It accounts for byte and job budgets. If the next required job cannot fit, that job and the remainder stay pending and no background work is admitted to that batch. Once all required jobs fit, configured aged slots are reserved for the oldest eligible background work before filling the remaining budget by score. Background candidates sharing a required chunk key are skipped. The reserved slots give aging work a share of surplus capacity when its bytes fit.

The scorer does not infer a committed dependency. The caller must supply the required stream from the authoritative engine and keep exact revisions pinned throughout execution. Persistent observation collection, actual queue admission, scheduler fairness under gameplay load and integration with speculative prefetch remain open.

## Verification

On Zorin OS 18.2 with JDK 25, `./gradlew --no-daemon :failguard-storage:test --warning-mode fail` passed the chunk priority suite. Tests cover brief visits, reason codes, required order and blocking, bounded aged capacity, exclusion of duplicate optional identities and deterministic scheduling under seeded input shuffles.

Review regression controls fix numeric dwell, repetition, recency and proximity weights as independent expected values. The one-slot check verifies that tier and weight outrank waiting time when aged allocation is disabled. `./gradlew --no-daemon :failguard-storage:test --tests '*ChunkPriorityTest' --warning-mode fail` passed.
