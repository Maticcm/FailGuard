# FailGuard development coordination

The shared integration branch is `failguard/foundation`. Discuss cross-workstream changes in [GitHub issue #1](https://github.com/Maticcm/FailGuard/issues/1). Each focused pull request should link its issue and target `failguard/foundation`.

## Workstreams

| Owner | Scope | Working branch and status |
| --- | --- | --- |
| Lead engineer | Authoritative gameplay capture, tick replication, prepared journal and authoritative commitment, MariaDB ownership fencing, Velocity serving, failover and failback | `failguard/foundation` and [development state](DEVELOPMENT_STATE.md) |
| AGENT-02 | World and file synchronization, file management, hashing, manifests, Merkle indexes, incremental transfers, binary deltas, compression, deduplication, chunk indexing and priorities, predictive caching, conservative pruning and storage management | Independent `agent02/*` branches and `docs/agents/AGENT-02.md`, maintained by AGENT-02 |

AGENT-02 can develop and verify synchronization against synthetic immutable checkpoints while the lead qualifies live capture. M8's authoritative activation gate still depends on M6. For M11, AGENT-02 owns storage and chunk policy. The lead retains the authority, journal retention and release semantics that those policies must respect.

## Shared contracts

- The lead supplies the authoritative checkpoint identity from MariaDB and the recoverable journal. Proposals for synchronization metadata identify the cluster or stream, committed tick and sequence/hash, capture epoch, generation, world and dimension identities, and applicable format and deployment versions. Agree on the concrete encoding and conflict behavior in the linked issue before either implementation depends on it.
- Synchronization stages immutable inputs and reports integrity, completeness and durability for the exact generation. Its manifest verifies bytes and membership. The authority path independently selects the SQL commit head, verifies matching state and controls activation, ownership and player admission. Matching manifest hashes alone carry no serving authority.
- The shared Java `CommittedHead` takes the stream, committed epoch, tick, operation and canonical mutation digest from `CommitStore.committedHead`. The current serving epoch and deployment manifest identity remain separate. A temporary reader pin must serialize with retention and close child reads before releasing its references. [Checkpoint discussion](https://github.com/Maticcm/FailGuard/issues/1#issuecomment-7597726691)
- Keep player, container, entity, chunk and database state together where required by the same committed operation. The lead decides which journal positions and checkpoints remain necessary for recovery. Retention and pruning require that answer before removing data. Priority affects background work and preserves the mandatory commit sequence.
- Use a private validated staging root. Preserve host-specific overrides and secrets. Keep region activation outside a running world's active files. Native capture crosses the thread boundary only as an immutable record. Stock platform pins and release gates are shared.
- Discuss schema migration numbers, protocol and format identifiers, dependency changes, native storage hooks, shared module APIs and build or workflow changes in the issue before writing independently against a proposed contract. Record decisions in the owning specification or an architectural decision record.

## Pull request handoff

1. Link the issue, workstream and roadmap IDs. Record the base commit, supported scope, exact commands, observed results and unresolved dependencies. Include corruption, restart, resume and stale-generation evidence where applicable.
2. Keep implementation changes in the owning branch. For shared files, explain the contract change and let the other workstream review the affected interface. Preserve both agents' updates when refreshing the technical roadmap and development log.
3. Before review, sync with the integration branch, regenerate README progress from the public roadmap and run `python tools/roadmap.py --check`. Merge conflicts in generated progress are resolved by regenerating from the merged requirements. Leave experimental and broader requirements open until their exit gates pass.
4. The lead reviews consistency, filesystem safety, resource bounds, compatibility and tests. The lead reruns affected checks and confirms hosted CI before integrating verified work. Cite the resulting commit and evidence in the linked issue.
