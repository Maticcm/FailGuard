# Synchronization foundations

The Java filesystem primitives live in `com.maticcm.failguard.storage.sync` inside `failguard-storage`. Inventory scans are synchronous worker operations over configured, operator-controlled roots. Each scan opens a directory tree for metadata inspection. Callers must control namespace changes during the scan. Use private offline roots for ingestion or staging.

## Inventory and deployment policy

| Category | Default disposition |
| --- | --- |
| World metadata, regions, entities, POI, player data, world datapacks | Require an authoritative snapshot |
| Plugin JARs, plugin configurations, plugin-local data, server software and deployment configuration, root deployment datapacks, resource packs, startup scripts | Require explicit review |
| Host settings, cluster configuration, credential-like names, generated data, logs, temporary data, cache files and locks | Exclude |
| Unknown files and unsupported filesystem objects | Exclude |

Configure world roots relative to each scan root. The player category covers legacy paths and the pinned Paper 26.3 paths under `players/data`, `players/advancements` and `players/stats`. Approval identifies an exact deployment path and makes it eligible for offline staging review. Exclusions match whole paths and subtrees, take precedence over approval and use portable case matching. Approval carries no activation permission. Configurations, databases, archives and binaries can carry credentials under ordinary names. Review must cover the exact bytes before export. Transferred scripts must stay inert.

The inventory keeps original case and uses case-insensitive identities to reject ambiguous mappings, including directory collisions. The portable alphabet is ASCII letters, digits, dot, underscore, hyphen and interior spaces, with slash as the separator. It excludes traversal, drive paths, streams, reserved Windows device names, short-name alias syntax, and trailing dots or spaces. Bounds cover depth, total file and directory names, component length and relative path length. Entries are sorted and immutable. Links are excluded and symlink roots or directory redirects fail validation. Windows filename checks are tested through portable strings. Native Windows filesystem qualification remains open.

The inventory exposes size and modification time as reconciliation inputs. Snapshot hashing consumes a separately controlled source root.

## Inventory verification

On Zorin OS 18.2 with Temurin 25.0.5.1, the baseline `./gradlew --no-daemon test` at `efa636b` passed. `./gradlew --no-daemon :failguard-storage:test` passed the inventory controls for category and policy mapping, exclusion precedence, world datapack gating, portable names, case-colliding directories, symlink exclusion and scan limits.

## Snapshot hashing

The blocking file observer uses the existing Bouncy Castle BLAKE3 dependency and a 64 KiB buffer. It requires a regular file beneath a private snapshot root, enforces the caller's file-size bound, compares two independent reads, checks file identity and metadata around the operation, and honors interruption. The caller must control directory entries and snapshot writers throughout the read. These checks detect changes and corruption under that contract. A digest represents observed content and still requires comparison with the expected deployment or recovery artifact.

`./gradlew --no-daemon :failguard-storage:test --warning-mode fail` checks the empty and `abc` vectors, a file spanning three full buffers, length and size limits and interruption. A deterministic test rewrites a real open file between passes, restores its original modification time and confirms rejection at the original size. The checks use synthetic files. [Published BLAKE3 vectors](https://llvm.googlesource.com/llvm-project/+/refs/tags/llvmorg-16.0.0/llvm/unittests/Support/BLAKE3Test.cpp)

## Local deployment manifests

Version 1 uses canonical big-endian binary encoding. The header includes `FGDM`, the version, source/deployment UUIDs, generation, creation time supplied by the caller, a parent digest for generations after one, and the number of entries. Entries are strictly sorted by portable relative path using its original case. An entry records its revision and an explicit live or tombstone tag. Live entries record the deployment category, 32-byte BLAKE3 digest and length. Strings are length-prefixed ASCII. Read limits are 200,000 entries and 32 MiB. The digest of the complete encoding is the manifest ID.

A new generation is built from complete reviewed membership. Each changed entry receives the new generation number as its revision. Unchanged entries and existing tombstones retain their revisions. Omitted live entries become tombstones and can be superseded only by new membership in a validated successor. Validation compares a candidate directly with its caller-supplied trusted parent and checks for dropped entries, stale revisions and source/deployment mismatch. File paths and their directory prefixes must agree on case, with distinct identities for each portable key. The local format is scoped to one deployment source. Source handoff, format negotiation and authoritative checkpoint binding remain external integration work.

Exact-byte approval matches an allowed offline staging path to its reviewed digest. The local manifest catalog stores immutable objects by digest in a validated private directory. It forces a temporary file before same-directory atomic publication, verifies published bytes on load and leaves unfinished temporary files invisible to readers. A caller supplies the trusted ID. The catalog allocates no authoritative head, and it has no authority to activate a deployment or reclaim pending files. Process-crash evidence covers publication. Power-loss durability, directory synchronization, cleanup and native Windows qualification remain open.

`./gradlew --no-daemon :failguard-storage:test --warning-mode fail` verified deterministic encodings, corruption and truncation rejection, directory aliases, direct lineage and tombstones, exact-byte approval, and concurrent publication of the same manifest. A test supervisor forcibly terminated two child JVMs after file force and before publication, and after publication. The restart oracle found the forced temporary file without a published manifest at the first boundary, then successfully retried. At the second boundary it independently loaded and compared the published bytes.

## Snapshot hashing benchmark

After the storage test build, run the manual Java probe against an empty scratch directory.

```bash
snapshot_benchmark_dir=$(mktemp -d)
snapshot_bouncycastle_jar=$(rg --files --hidden ~/.gradle/caches/modules-2/files-2.1/org.bouncycastle/bcprov-jdk18on/1.87 -g '*.jar' | head -1)
java -Xms64m -Xmx64m -cp "failguard-storage/build/classes/java/main:failguard-storage/build/classes/java/test:$snapshot_bouncycastle_jar" com.maticcm.failguard.storage.sync.SnapshotHashBenchmark "$snapshot_benchmark_dir"
rmdir "$snapshot_benchmark_dir"
```

On Zorin OS 18.2, Temurin 25.0.5.1 and an Intel Core i7-5500U, five warm-cache samples observed 82.98–113.91 MiB/s of verified content, with an 88.55 MiB/s median. Each sample verified the same 128 MiB seeded file after three warmups. CPU time varied from 1.11–1.52 s and allocated bytes were about 12.65 MB per sample. The JVM used a 64 MiB heap and the reader used a 64 KiB buffer per operation. CPU and throughput samples include concurrent development work. Heap occupancy, cold disk throughput and live-server impact remain unmeasured.

## Detached staging

The staging worker takes a caller-selected deployment manifest, local policy and a content source. Before opening payloads it validates every live path and category and accounts for file, directory and byte limits. It writes into a private temporary directory, verifies exact length and digest while copying and forces each file. A tree audit then compares every file and expected directory with the manifest, refuses extras and rehashes the staged files. A validated tree is atomically published under its manifest ID. Existing trees are audited before reuse. Tombstones omit files from the new generation and leave older trees intact.

The caller supplies stable private roots and current authorization before using the result. Staging carries no active server path, runtime command execution or world-activation permission. Published generations retain their independent lifetimes. Abandoned unpublished trees can be cleaned after a process exits. Same-filesystem atomic publication has process-crash evidence. Directory-entry persistence under power loss and native Windows behavior still need qualification.

`./gradlew --no-daemon :failguard-storage:test --warning-mode fail` verified rejection of ineligible, oversized, malformed and corrupted payloads and unexpected tree members. Two child JVMs were forcibly killed on either side of directory publication. Restart rejected the unpublished tree and retried it. The published tree was independently rehashed and compared with the fixture bytes.

The detached result identifies exact verified member paths and BLAKE3 descriptors, and records the durability achieved by that invocation. Rechecking an existing directory yields integrity evidence only. A successful new publication reports forced member files and a same-directory atomic move. No durability enum establishes directory-entry survival through power loss or authorizes serving.

## Abandoned deployment staging

A staging root is private to the storage worker. A local custody lock serializes publishers and explicit cleanup within and across cooperating JVMs. Cleanup recognizes only the unpublished generation names created by the staging writer. It first checks every candidate against a caller-supplied entry limit and refuses redirected or nonregular entries. Published generations and unrelated entries remain intact. If cleanup is interrupted after its preflight, a later call can finish the partially removed tree. This operation does not determine published generation retention or reclaim transfer data.

On Zorin OS 18.2 with JDK 25, `./gradlew --no-daemon clean test --warning-mode fail` passed 33 tests, including 25 storage tests, with zero failures or skips. A child JVM held staging custody while blocked before publication. Cleanup was refused during that interval. After the child was forcibly killed, the test observed a budget refusal followed by removal of one abandoned tree and successful re-staging. A published tree survived cleanup after a separate abrupt exit. An invalid candidate caused cleanup to fail before modifying other entries. This establishes process-failure behavior on Linux. Native Windows cleanup qualification remains open.

The full suite also passed 34 tests, including 26 storage tests, when run in a private Linux mount namespace with a 2 MiB `tmpfs`. The test filled that actual filesystem to zero usable bytes, observed the new generation fail without publication, reverified the published predecessor, reclaimed the test pressure and successfully retried with exact bytes. This establishes behavior under a Linux filesystem capacity error. Storage-media and power-loss faults remain separate.

```bash
staging_tmpfs=$(mktemp -d)
trap 'rmdir "$staging_tmpfs"' EXIT
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$HOME/.gradle}"
unshare --user --map-root-user --mount --propagation private bash -c '
  set -e
  mount -t tmpfs -o size=2m,nosuid,nodev,noexec tmpfs "$1"
  trap '\''umount "$1"'\'' EXIT
  FAILGUARD_TEST_STAGING_TMPFS="$1" ./gradlew --no-daemon clean test --warning-mode fail
' _ "$staging_tmpfs"
```
