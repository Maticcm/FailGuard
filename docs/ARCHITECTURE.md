# Architecture

```mermaid
flowchart LR
    Client --> Proxy[Velocity admission and routing]
    Proxy --> Active[Active Paper simulation]
    Active -->|Prepared records| Standby[Standby Paper local journal]
    Standby -->|Verified durable receipts| Active
    Active --> DB[(Shared MariaDB epoch and commit head)]
    Standby --> DB
    Proxy --> DB
```

This diagram represents the target architecture. The foundation implements only lifecycle entry points. The active and standby each own their local world data. MariaDB decides the commit lineage and eligible relational changes. The standby owns its local prepared bytes. Velocity is the client-facing admission boundary, with independent backend enforcement required even during proxy races.

Subsystem responsibilities, failure handling and verification requirements are in the [implementation plan](IMPLEMENTATION_PLAN.md). Read the [consistency model](CONSISTENCY_MODEL.md) before modifying any data or admission boundary.

## Decision record

- **ADR 001: Shared decision store and local world data.** A database transaction can order authority, marker and participating SQL writes. Prepared local records keep bulk world data off the database. Durability and trust assumptions must be validated.
- **ADR 002: Prove a narrow scope first.** Stock plugin requirements leave capture, external side effects and restore barriers unresolved. Use exact-build experiments and independent gameplay oracles before any strict activation.
- **ADR 003: Two runtime modules.** Deploy Paper and Velocity independently. Keep experimental code in a separate testing module. Introduce shared and infrastructure modules with their first substantive implementation.
