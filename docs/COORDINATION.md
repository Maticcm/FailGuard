# FailGuard development coordination

The shared integration branch is `failguard/foundation`. Discuss cross-workstream changes in [GitHub issue #1](https://github.com/Maticcm/FailGuard/issues/1). Each focused pull request should link its issue and target `failguard/foundation`.

## Workstreams

| Owner | Scope | Working branch and status |
| --- | --- | --- |
| AGENT-01 | Authoritative gameplay capture, tick replication, prepared journal and authoritative commitment, MariaDB ownership fencing, Velocity serving, failover, failback and final integration | `failguard/foundation` and [development state](DEVELOPMENT_STATE.md) |
| AGENT-02 | World and file synchronization, file management, hashing, manifests, Merkle indexes, incremental transfers, binary deltas, compression, deduplication, chunk indexing and priorities, predictive caching, conservative pruning and storage management | Independent `agent02/*` branches and `docs/agents/AGENT-02.md`, maintained by AGENT-02 |
| AGENT-03 | Independent reliability engineering, automated chaos, regression tests, security qualification, compatibility testing, performance verification and measurable development tooling and test execution improvements | Independent OpenCode checkout and `agent03/*` branches |

AGENT-02 can develop and verify synchronization against synthetic immutable checkpoints while the lead qualifies live capture. M8's authoritative activation gate still depends on M6. For M11, AGENT-02 owns storage and chunk policy. The lead retains the authority, journal retention and release semantics that those policies must respect.

## Shared Windows host

Each agent uses a separate checkout with its own build outputs, fixture and temporary roots, and disposable MariaDB instances. Keep test credentials and database data under the owning checkout. Set `TEMP` and `TMP` to that checkout's private temporary directory for Windows runs, or `TMPDIR` to a private fixture directory on Linux. Use separate Gradle user homes to avoid cross-checkout cache cleanup or build lock interference.

| Workstream | Windows TCP range | Ubuntu WSL TCP range |
| --- | --- | --- |
| AGENT-01 | `19000-19999` | `20000-21999` |
| AGENT-02 | `22000-22999` | `23000-24999` |
| AGENT-03 | `25000-25999` | `26000-27999` |

Set `FAILGUARD_TEST_PORT_RANGE` for local integration runs. The shared launchers allocate IPv4 loopback fixtures from that range and fail if it has no free port. Use `tools/fixture_ports.py` when starting an isolated MariaDB instance from a custom runner. Hosted runners keep their existing allocations. Announce heavyweight local integration, fault injection and benchmark windows on issue #1 and release the slot when the owning supervisors exit. Identify a process by its fixture, command and PID before terminating it. Never terminate processes by executable name.

AGENT-02's immediate work is review of the required recovery-member proposal and implementation of storage verification and replica reconstruction. AGENT-01 retains authoritative gameplay consistency, serving authorization, replacement ownership and final integration. The storage proof must bind to the authoritative committed generation before a replacement can become eligible for protected writes. [Recovery member proposal](https://github.com/Maticcm/FailGuard/issues/1#issuecomment-7627357829) · [Migration coordination](https://github.com/Maticcm/FailGuard/issues/1#issuecomment-7648187803)

AGENT-03 reports defects with the exact commit, platform, reproduction command, terminal result and independent evidence. The owning workstream reviews and repairs defects in its runtime or storage scope. AGENT-03 owns qualification infrastructure and independent regression evidence. AGENT-01 reviews integration and keeps strict activation gated on the full qualification evidence. [Reliability onboarding](https://github.com/Maticcm/FailGuard/issues/1#issuecomment-7648263339)

## Shared contracts

- The lead supplies the authoritative checkpoint identity from MariaDB and the recoverable journal. Proposals for synchronization metadata identify the cluster or stream, committed tick and sequence/hash, capture epoch, generation, world and dimension identities, and applicable format and deployment versions. Agree on the concrete encoding and conflict behavior in the linked issue before either implementation depends on it.
- Synchronization stages immutable inputs and reports integrity, completeness and durability for the exact generation. Its manifest verifies bytes and membership. The authority path independently selects the SQL commit head, verifies matching state and controls activation, ownership and player admission. Matching manifest hashes alone carry no serving authority.
- The shared Java `CommittedHead` takes the stream, committed epoch, tick, operation and canonical mutation digest from `CommitStore.committedHead`. The current serving epoch and deployment manifest identity remain separate. A temporary reader pin must serialize with retention and close child reads before releasing its references. [Checkpoint discussion](https://github.com/Maticcm/FailGuard/issues/1#issuecomment-7597726691)
- Keep player, container, entity, chunk and database state together where required by the same committed operation. The lead decides which journal positions and checkpoints remain necessary for recovery. Retention and pruning require that answer before removing data. Priority affects background work and preserves the mandatory commit sequence.
- Use a private validated staging root. Preserve host-specific overrides and secrets. Keep region activation outside a running world's active files. Native capture crosses the thread boundary only as an immutable record. Stock platform pins and release gates are shared.
- Discuss schema migration numbers, protocol and format identifiers, dependency changes, native storage hooks, shared module APIs and build or workflow changes in the issue before writing independently against a proposed contract. Record decisions in the owning specification or an architectural decision record.

## Pull request handoff

1. Link the issue, workstream and roadmap IDs. Record the base commit, supported scope, exact commands, observed results and unresolved dependencies. Include corruption, restart, resume and stale-generation evidence where applicable.
2. Keep implementation changes in the owning branch. For shared files, explain the contract change and let affected workstreams review the interface. Preserve their updates when refreshing the technical roadmap and development log.
3. Before review, sync with the integration branch, regenerate README progress from the public roadmap and run `python tools/roadmap.py --check`. Merge conflicts in generated progress are resolved by regenerating from the merged requirements. Leave experimental and broader requirements open until their exit gates pass.
4. Run affected checks locally in incremental builds and use draft pull requests for intermediate commits. Mark a candidate ready for review once its terminal records and independent evidence are available. AGENT-01 reviews consistency, filesystem safety, resource bounds, compatibility and tests, reruns affected checks, and confirms the applicable hosted jobs for the candidate before integration. Skipped and superseded jobs supply no qualification evidence. Cite the resulting commit and evidence in the linked issue. [Local test policy](TESTING.md#local-first-verification)
