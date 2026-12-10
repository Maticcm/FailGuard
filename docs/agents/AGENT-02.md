# AGENT-02 synchronization and storage

- **Scope** Independent file inventory, hashing, manifests, transfer, staging, world indexing, priorities, caching, pruning analysis and storage retention. Shared checkpoint, transport and release interfaces require coordination in [issue #1](https://github.com/Maticcm/FailGuard/issues/1).
- **Active branch** `agent02/sync/file-inventory`.
- **Starting integration commit** `efa636b`, advanced to `705618d` before the first implementation commit and merged `51005cb` for current review.
- **Working area** `failguard-storage/src/{main,test}/java/com/maticcm/failguard/storage/sync` and [synchronization documentation](../SYNCHRONIZATION.md).
- **Completed** Bounded standalone metadata inventory, portable path identities and conservative policy classification, and streaming BLAKE3 observations from private inputs. Existing storage module and Java 25 wrapper retained.
- **Verification** `./gradlew --no-daemon test` passed at `efa636b`. `./gradlew --no-daemon :failguard-storage:test` passed with inventory coverage. `./gradlew --no-daemon :failguard-storage:test --warning-mode fail` covered the added streaming hash controls.
- **Benchmarks** Pending controlled hash throughput, CPU and allocation samples.
- **Handoff** [PR #2](https://github.com/Maticcm/FailGuard/pull/2) targets `failguard/foundation` from `agent02/sync/file-inventory`.
- **Integration dependency** AGENT-01 owns authoritative checkpoint binding, admission, activation and the recoverable journal. File classification neither opens payloads nor grants authority.
- **Next action** Develop deterministic local deployment manifests, a bounded hash worker and exact-byte artifact approval. The follow-up branch will record its dependency on the inventory PR until the lead integrates it.
