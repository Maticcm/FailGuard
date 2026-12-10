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

## Background hash worker

A dedicated worker accepts immutable snapshot-read requests without inspecting the filesystem on submission. Worker count, queued requests, file size and shutdown deadline are bounded. Saturation rejects the new request. Cancellation removes queued work immediately and interrupts active reads. Shutdown interrupts outstanding work and waits off the simulation thread. A stopped pool rejects submissions.

`./gradlew --no-daemon :failguard-storage:test --warning-mode fail` verified a real asynchronous snapshot read and file-size rejection. A controlled worker fixture verified saturation, queue release on cancellation, interruption, shutdown and refusal of new work after shutdown. Persistent content reuse still requires verified content identity.
