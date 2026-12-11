# Local content catalog

The worker-owned catalog accepts BLAKE3-addressed blobs of expected length. A private root and exclusive local file lock serialize publication and reference operations. New blobs are checked while streaming, forced to a temporary file and atomically published. Duplicate writes reuse the verified object. Object size, aggregate stored payload bytes, blob count and retained reference memberships have explicit limits.

An immutable retained reference binds an externally supplied reference ID to canonical sorted blob IDs. The catalog verifies all member bytes before recording the reference. Its integrity digest also binds the reference ID, so a renamed file or altered membership is rejected. Reopening retains documented references and rejects conflicting reuse of the same ID.

Read-only accounting reports catalog payload bytes and existing blobs with no recorded reference. A missing referenced blob or unreadable reference fails accounting. Unfinished work can still require an unreferenced blob, and the catalog exposes no collection or deletion operation. Transfer pins, recovery headroom, safe reference release and cleanup require lifecycle decisions from the owning subsystem. Repeated full scans and end-to-end reuse costs remain to be benchmarked.

## Verification

On Zorin OS 18.2 with JDK 25, `./gradlew --no-daemon :failguard-storage:test --warning-mode fail` verified concurrent same-content reuse, duplicate membership, retained identity conflicts, corrupt references, missing and corrupt blobs, byte and count limits and exclusive local custody. Two actual child JVMs were forcibly killed after publishing a blob and after publishing its retained reference. The reopen oracle verified the bytes and exactly the expected reference state.

The full storage suite also verified that a duplicate open in one JVM leaves custody held against an independent child JVM. This uses the shared lock-path reservation from PR #19.

## Local read pins

A reader can pin an existing retained reference under the catalog's exclusive custody. The handle exposes an immutable member descriptor map and bounded read streams. Every opened member is checked against its exact length and digest before the reader is returned. The catalog caps total live pins, pinned membership and child streams. Close ends the pin's child reads before releasing the temporary pin, and catalog close fails while a pin is still active.

Temporary pins preserve local custody for readers. Their release leaves permanent references intact. Retained-reference release and staging receipt verification still require the authority owner’s policy. The local pin result gives no serving permission.

`./gradlew --no-daemon :failguard-storage:test --warning-mode fail` verified independent sibling handles, exact identity and corruption checks, bounded readers, child closure and permanent reference preservation.


## Committed recovery generation pins

The recovery caller supplies the immutable `CommittedHead` returned by the authority and the selected deployment manifest digest. The storage catalog derives a local reference identity with BLAKE3. The fixed input is the ASCII domain `FailGuard local recovery reference v1`, the stream UUID, committed epoch, tick, operation UUID, canonical mutation digest and deployment manifest digest. Each UUID is two big-endian longs, epoch and tick are big-endian longs and each digest occupies 32 raw bytes. The local key preserves the existing catalog reference format.

`retainRecovery` takes the caller's complete member set and verifies every blob before publication. Retaining the same generation with different membership fails. `pinRecovery` resolves that exact retained identity and exposes an immutable member descriptor map and bounded streams. Opening each stream verifies the blob bytes. Closing the pin closes its child reads and preserves the retained reference. The caller establishes checkpoint coverage independently before use. Selection of the live serving authority, reference retirement and activation remain separate gates.

Shipped Paper uses this interface for the connected chest-transfer profile. It obtains the expected lineage from the locked commit records, checks the exact pinned membership, and restores from its pinned head. A separate manifest identifies the approved fixture deployment. The pin survives successive proxy boots during staging and remains open through read-only admission. [Connected fixture](DISTRIBUTED_PAPER_FIXTURE.md)

On Zorin OS 18.2 with JDK 25, `./gradlew --no-daemon clean test --warning-mode fail` passed 112 tests with no failures. Four platform and opt-in fixture cases skipped. Tests covered changes to every committed-head field and the deployment digest, conflicting membership, same-length corruption, child closure and permanent retention after close. The existing catalog child trials forcibly killed a worker after blob publication and after recovery-reference publication. Reopening required the exact generation with independently checked payloads.

The native offline workflow runs the deployment pipeline, catalog, local pin and committed-generation pin tests on Linux and Windows. Each fixture starts from its physical temporary directory. Hosted run [48777056602](https://github.com/Maticcm/FailGuard/actions/runs/48777056602) at `f0e2cd5` passed all 15 cases on each operating system with zero skips, including the forcibly terminated catalog worker.
