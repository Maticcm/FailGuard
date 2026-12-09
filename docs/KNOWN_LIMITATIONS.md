# Known limitations

The current development build does not protect a cluster or change routing. It has no production consistency envelope, MariaDB integration, journal, replication, world synchronization, maintenance or failover. Stock Paper exposes useful observation APIs. Exact recovery requires additional evidence for native state, simulation control and authoritative egress. Arbitrary plugin writes cannot be included without cooperation. See the [feasibility report](TECHNICAL_FEASIBILITY.md).

The separate connected fixture handles one quick-move between one chest and one player. It proves read-only recovery of the supported committed state after backend socket loss and fails closed on a restarted proxy. Safe proxy restart recovery, protection from all gameplay inputs and continued protected writes after redundancy loss remain open. See the [crash fixture](DISTRIBUTED_PAPER_FIXTURE.md).
