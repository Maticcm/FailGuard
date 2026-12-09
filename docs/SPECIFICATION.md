# Product specification

FailGuard's deliverable is two independently installable plugins for a two-backend Paper cluster fronted by Velocity. One shared MariaDB coordinates authority and eligible persistent state. World storage remains local. Operators pair nodes, verify the baseline and explicitly enable protection.

The protected contract targets zero lost committed ticks in the qualified envelope, strict single-writer semantics, and success effects delayed until recoverability. Recovery chooses the exact last committed supported consistency group. During an unsafe condition pause protected admission and report why. Report successful recovery separately from a 30-second critical timing breach.

Operators can maintain a continually ready standby, transfer ownership for planned work and later restore redundant operation. Provide explainable background sync and storage prioritization, conservative pruning, and diagnostic workflows. Host credentials and deployment-specific settings stay local. Protection of third-party SQL and other irreversible actions requires integration.

The [plan](IMPLEMENTATION_PLAN.md) defines detailed subsystem requirements and targets. The [consistency model](CONSISTENCY_MODEL.md) defines the safety contract. No production recovery envelope is currently qualified.
