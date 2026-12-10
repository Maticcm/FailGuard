# AGENT-02 synchronization and storage

- **Scope** Independent file inventory, hashing, manifests, transfer, staging, world indexing, priorities, caching, pruning analysis and storage retention. Shared checkpoint, transport and release interfaces require coordination in [issue #1](https://github.com/Maticcm/FailGuard/issues/1).
- **Active branch** `agent02/sync/deployment-manifests`. This branch depends on [inventory PR #2](https://github.com/Maticcm/FailGuard/pull/2). Prepare subsequent standalone work from the latest integration branch where possible.
- **Starting integration commit** `efa636b` for inventory. Inventory refreshed to `51005cb`. Manifests started from inventory commit `50dff82` and include refreshed inventory commit `da89b21`.
- **Working area** `failguard-storage/src/{main,test}/java/com/maticcm/failguard/storage/sync` and [synchronization documentation](../SYNCHRONIZATION.md).
- **Completed** Bounded portable inventory, stable streaming BLAKE3 observations, exact-byte deployment approval, canonical versioned local manifests and process-crash-verified atomic publication.
- **Verification** `./gradlew --no-daemon test` passed on the initial baseline. `./gradlew --no-daemon test --warning-mode fail` passed on refreshed inventory. `./gradlew --no-daemon :failguard-storage:test --warning-mode fail` passed the deployment manifest suite. The roadmap generator and check passed.
- **Benchmarks** On a Zorin OS 18.2 laptop, five 128 MiB warm-cache two-pass hash samples took 82.98–113.91 MiB/s, 1.11–1.52 s CPU per sample and about 12.65 MB allocated per sample. [Command and environment](../SYNCHRONIZATION.md#snapshot-hashing-benchmark)
- **Handoff** Inventory PR #2 awaits lead review and hosted checks. The deployment manifest branch will be submitted as a draft while the parent remains open.
- **Integration dependency** AGENT-01 owns authoritative checkpoint binding, admission, activation and the recoverable journal. The deployment schema carries no authoritative checkpoint reference. [Handoff proposal](https://github.com/Maticcm/FailGuard/issues/1#issuecomment-7596618974)
- **Next action** Verify manifest comparison and evaluate Merkle indexing against a linear comparison, then implement reconciliation. Independent read-only Anvil layout work can proceed while integration reviews are pending.
