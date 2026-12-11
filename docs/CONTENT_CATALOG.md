# Local content catalog

The worker-owned catalog accepts BLAKE3-addressed blobs of expected length. A private root and exclusive local file lock serialize publication and reference operations. New blobs are checked while streaming, forced to a temporary file and atomically published. Duplicate writes reuse the verified object. Object size, aggregate stored payload bytes, blob count and retained reference memberships have explicit limits.

An immutable retained reference binds an externally supplied reference ID to canonical sorted blob IDs. The catalog verifies all member bytes before recording the reference. Its integrity digest also binds the reference ID, so a renamed file or altered membership is rejected. Reopening retains documented references and rejects conflicting reuse of the same ID.

Read-only accounting reports catalog payload bytes and existing blobs with no recorded reference. A missing referenced blob or unreadable reference fails accounting. Unfinished work can still require an unreferenced blob, and the catalog exposes no collection or deletion operation. Transfer pins, recovery headroom, safe reference release and cleanup require lifecycle decisions from the owning subsystem. Repeated full scans and end-to-end reuse costs remain to be benchmarked.

## Verification

On Zorin OS 18.2 with JDK 25, `./gradlew --no-daemon :failguard-storage:test --warning-mode fail` verified concurrent same-content reuse, duplicate membership, retained identity conflicts, corrupt references, missing and corrupt blobs, byte and count limits and exclusive local custody. Two actual child JVMs were forcibly killed after publishing a blob and after publishing its retained reference. The reopen oracle verified the bytes and exactly the expected reference state.

The full storage suite also verified that a duplicate open in one JVM leaves custody held against an independent child JVM. This uses the shared lock-path reservation from PR #19.

## Local read pins

A reader can pin an existing retained reference under the catalog's exclusive custody. The handle exposes an immutable member descriptor map and bounded read streams. Every opened member is checked against its exact length and digest before the reader is returned. The catalog caps total live pins, pinned membership and child streams. Close ends the pin's child reads before releasing the temporary pin, and catalog close fails while a pin is still active.

Temporary pins preserve local custody for readers. Their release leaves permanent references intact. The authoritative head type, retained-reference release policy and staging receipt binding remain pending coordination. The local pin result gives no serving permission.

`./gradlew --no-daemon :failguard-storage:test --warning-mode fail` verified independent sibling handles, exact identity and corruption checks, bounded readers, child closure and permanent reference preservation.
