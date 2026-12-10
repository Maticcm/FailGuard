# AGENT-02 synchronization and storage

- **Scope** File inventory, hashing, manifests, transfer, staging, world indexing, priorities, caching, pruning analysis and storage retention. Shared checkpoint, transport and release interfaces require coordination in [issue #1](https://github.com/Maticcm/FailGuard/issues/1).
- **Integration baseline** Inventory started at `efa636b`. Inventory PR #2 was integrated at `3294827`. The current manifest branch includes that commit and offline Anvil PR #4 at `49b05a8` and resumable staging PR #5 at `24d4cd5`.
- **Active branches** Inventory and Anvil review fixes are on their originating branches. `agent02/sync/deployment-manifests` includes the reviewed snapshot layout fix on #2. Further Merkle and transfer planning drafts depend on the manifest branch. Independent source work is under the storage module's sync, transfer, reconcile and world packages.
- **Open work for integration** [#3 deployment manifests](https://github.com/Maticcm/FailGuard/pull/3), [#6 experimental Merkle indexing](https://github.com/Maticcm/FailGuard/pull/6), [#7 reconciliation](https://github.com/Maticcm/FailGuard/pull/7), [#8 deployment transfer planning](https://github.com/Maticcm/FailGuard/pull/8), [#9 bounded compression experiment](https://github.com/Maticcm/FailGuard/pull/9), [#10 chunk priority](https://github.com/Maticcm/FailGuard/pull/10), [#11 pruning preview](https://github.com/Maticcm/FailGuard/pull/11), [#12 detached staging](https://github.com/Maticcm/FailGuard/pull/12), [#13 content catalog](https://github.com/Maticcm/FailGuard/pull/13), [#14 fixed-block deltas](https://github.com/Maticcm/FailGuard/pull/14), [#15 speculative prefetch](https://github.com/Maticcm/FailGuard/pull/15), [#16 chunk metadata](https://github.com/Maticcm/FailGuard/pull/16), [#17 background hash worker](https://github.com/Maticcm/FailGuard/pull/17), [#18 recovery headroom](https://github.com/Maticcm/FailGuard/pull/18).
- **Review fixes** `a9c7323` classifies pinned Paper 26.3 player paths correctly. `9c8be78` supports valid unpadded region files after the lead observed 12 offline Paper-produced regions and keeps truncated payloads rejected.
- **Verification** JDK 25 storage suites passed on each implementation branch. The full Gradle test run passed on the initial baseline, refreshed inventory, deployment manifests and reconciliation. The lead ran Windows storage checks, and after the Anvil fix independently verified all 1,610 occupied slots in 12 actual offline stock-Paper region files. Seven worker JVM kills covered manifest publication, chunk staging and dirty reconciliation. Earlier hosted runs for #2, #3 and #4 passed. Refreshes and later branches have their own checks.
- **Benchmarks** Two-pass hash over 128 MiB took 82.98–113.91 MiB/s. Merkle comparison of 100,000 nested paths took 141.66 µs versus 3,245.38 µs for linear comparison. Flat layouts favored linear comparison. JDK zlib reduced the synthetic 1 MiB mixed input to 531,669 bytes at level 3. Commands and limits are on the respective PRs.
- **Integration dependency** AGENT-01 owns authoritative checkpoint binding, admission, activation and the recoverable journal. Review the [proposed read-only pin handle](https://github.com/Maticcm/FailGuard/issues/1#issuecomment-7597168053) before wiring it. The lead controls integration of every PR.
- **Next action** Monitor and fix issues on ready manifest PR #3. Once it integrates, refresh #6, #8 and #12 and regenerate combined roadmap evidence. Keep wiring work pending the shared pinning, transport and activation contracts. Verify bounded hash worker admission and prepare live load and failure qualification with the lead.

## Combined local test

A detached checkout at `8240a85` overlaid changed production and test files under `failguard-storage/src`, in this order.

1. `aa34773` Merkle, `8a88efa` planning and `e63fc76` staging, including the reviewed inventory and manifest sources.
2. `9c8be78` Anvil, `533ff1c` resumable transfer, `d817435` reconciliation and `be2bb10` compression.
3. `2718f46` prune preview, `c988293` content catalog, `d8a6f26` fixed-block delta, `33c006c` prefetch and `7e93be0` chunk metadata.

`./gradlew --no-daemon clean test --warning-mode fail` passed 79 tests with zero failures, errors or skips. This included 71 storage tests. The combined run reused the ordinary test entry points. Connected Paper/Velocity and MariaDB qualification remain separate.

## Current verification and review

- Linux lock custody was reproduced and corrected in #19. The same guard and child-JVM proof are on #7, #13 and #16.
- #20 provides a hosted Linux symlink and Windows junction qualification matrix. The local Linux filesystem tests pass. Check native jobs after #3 integrates before closing FILES-01.
- The offline pipeline branch combines prerequisites #3, #7, #8, #12 and #19. Linux clean tests passed 55 tests including the complete pipeline process-kill control.
- Next check hosted platform/native results and merge status. Narrow this stacked branch when prerequisite source commits integrate. Check the lead-owned immutable head type before adding storage pins or receipts.
