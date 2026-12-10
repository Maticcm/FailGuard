# Engineering instructions

FailGuard is proprietary active-passive clustering for two stock Paper backends, one Velocity proxy and one shared MariaDB instance. World data lives locally. Keep production runtime inside the plugins. Mandatory external services beyond MariaDB, forks, agents, containers and native executables require a changed product mandate.

Read the plan, consistency model, feasibility report, roadmap and development log. Preserve one fenced writer and a recoverable immutable commit chain. Gate protected effects until durability and the authoritative decision are verified. Preserve item/economy groups and stop protected admission when safety cannot be established. Never splice independently recovered player and world state.

Access live Bukkit/NMS state on the owning thread. Publish immutable data through bounded queues. Keep network, database and disk waits off simulation threads, and explicitly shut down worker resources. Pin exact native adapters and require compatibility tests before enabling support. Stage files beneath validated roots, exclude secrets and host-specific settings, and avoid live region replacement. Require TLS, peer identity, minimal grants, bounded parsing and redacted diagnostics.

Add regression tests for consistency fixes. Use independent state and protocol oracles and real abrupt worker termination for process-crash claims. Record exact commands and observed results. Keep planned, experimental, verified and production-ready states distinct. Unsupported behavior must prevent strict activation.

Keep changes focused. Use descriptive imperative commit messages and separate planning from code. Update the roadmap and development log. Coordinate shared protocol/schema changes, version incompatibilities and test migration/resumption. Avoid production secrets, public release artifacts and unsupported guarantees. Do not copy upstream code or grant an open-source license to original FailGuard code.

Follow [workstream ownership and review](docs/COORDINATION.md). Coordinate shared checkpoint, protocol, schema and activation changes through the linked GitHub issue. Keep synchronization work on `agent02/*` and reserve `docs/agents/AGENT-02.md` for AGENT-02.

## Roadmap maintenance

Every agent must update the public ROADMAP.md and regenerate its README progress indicators in the same commit whenever a feature is implemented, modified, verified, removed, regresses or is found incomplete. Keep docs/ROADMAP.md aligned with the public statuses and open exit gates. Use stable requirement IDs and cite observed evidence for [x]. Reopen a requirement immediately if its evidence no longer supports completion.

Every milestone includes implementation, verification, roadmap status updates, progress regeneration, documentation, a focused Git commit and an immediate push when authenticated delivery is available. Run python tools/roadmap.py followed by python tools/roadmap.py --check before committing. Hosted CI rejects stale generated blocks.
