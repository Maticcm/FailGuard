# Derived chunk metadata index

The worker-owned index keys observations by world UUID, dimension and chunk coordinate. It keeps one compact checksummed object per 32-by-32 region. A record tracks observed digest, storage size, visit counts and duration, modification and synchronization observations, and protection, asset and change indicators. The caller supplies all observations. The index establishes no checkpoint authority.

Spatial lookup decodes only regions intersecting a requested rectangle. Query limits bound the number of regions and returned records. One region contains at most 1,024 records of 83 bytes each. Writers force an isolated temporary file and atomically replace the derived object. Incremental metadata updates preserve unrelated entries. A corrupt file refuses query and update, and the caller can rebuild that region from complete independent observations. Index removals change metadata only.

Runtime data collection, native indexing, dependencies, authoritative checkpoint binding and real large-world workloads remain open. The process-kill tests cover atomic replacement. Power-loss durability and native Windows behavior still need qualification.

## Verification

On Zorin OS 18.2 with JDK 25, `./gradlew --no-daemon :failguard-storage:test --warning-mode fail` verified queries crossing region boundaries, negative and extreme coordinates, dimension separation, update and removal, rebinding refusal, query limits and corruption recovery. Two actual child JVMs were killed before and after region-index replacement. Restart independently selected the complete expected observation in each case.

The full storage suite also verified that a duplicate open in one JVM leaves custody held against an independent child JVM. This uses the shared lock-path reservation from PR #19.
