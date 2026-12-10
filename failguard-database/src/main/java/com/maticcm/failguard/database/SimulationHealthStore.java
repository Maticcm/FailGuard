package com.maticcm.failguard.database;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;

/** Separate process and simulation liveness samples for the recorded owner. */
public final class SimulationHealthStore {
    private static final String PUBLISH = """
            INSERT INTO failguard_simulation_health_v1
                (stream_id, ownership_epoch, owner_session, heartbeat_sequence, completed_tick,
                 process_seen_at, simulation_seen_at)
            VALUES (?, ?, ?, ?, ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
            ON DUPLICATE KEY UPDATE
                simulation_seen_at = IF(VALUES(heartbeat_sequence) > heartbeat_sequence
                                        AND VALUES(completed_tick) > completed_tick,
                                        VALUES(simulation_seen_at), simulation_seen_at),
                process_seen_at = IF(VALUES(heartbeat_sequence) > heartbeat_sequence,
                                     VALUES(process_seen_at), process_seen_at),
                completed_tick = IF(VALUES(heartbeat_sequence) > heartbeat_sequence,
                                    GREATEST(completed_tick, VALUES(completed_tick)), completed_tick),
                heartbeat_sequence = GREATEST(heartbeat_sequence, VALUES(heartbeat_sequence))
            """;
    private static final String OBSERVE = """
            SELECT h.heartbeat_sequence, h.completed_tick,
                   TIMESTAMPDIFF(MICROSECOND, h.process_seen_at, UTC_TIMESTAMP(6)),
                   TIMESTAMPDIFF(MICROSECOND, h.simulation_seen_at, UTC_TIMESTAMP(6))
            FROM failguard_simulation_health_v1 h
            JOIN failguard_ownership_v1 o USING (stream_id, ownership_epoch, owner_session)
            WHERE h.stream_id = ? AND h.ownership_epoch = ? AND h.owner_session = ?
            """;

    public record Observation(long sequence, long completedTick, Duration processAge, Duration simulationAge) { }

    private final DataSource source;
    private final OwnershipStore ownership;

    public SimulationHealthStore(DataSource source) {
        this.source = Objects.requireNonNull(source);
        ownership = new OwnershipStore(source);
    }

    /**
     * Publishes a monotonic process heartbeat. Only a higher completed tick refreshes simulation age.
     * A stale lease is rejected. Publishing health never renews authority.
     */
    public boolean publish(OwnershipStore.Fence owner, long sequence, long completedTick) throws SQLException {
        if (sequence <= 0 || completedTick <= 0) {
            throw new IllegalArgumentException("Invalid simulation heartbeat");
        }
        byte[] stream = OwnershipStore.id(owner.stream());
        return ownership.inTransaction(connection -> {
            if (OwnershipStore.lockEpoch(connection, stream) != owner.epoch()
                    || OwnershipStore.currentLocked(connection, owner.stream(), stream).filter(owner::equals).isEmpty()) {
                return false;
            }
            try (var publish = OwnershipStore.statement(connection, PUBLISH)) {
                bindOwner(publish, owner);
                publish.setLong(4, sequence);
                publish.setLong(5, completedTick);
                publish.executeUpdate();
                return true;
            }
        });
    }

    /** Reports age in database time. Negative ages indicate a clock change and need separate handling. */
    public Optional<Observation> observe(OwnershipStore.Fence owner) throws SQLException {
        try (var connection = source.getConnection(); var select = OwnershipStore.statement(connection, OBSERVE)) {
            bindOwner(select, owner);
            try (var rows = select.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                return Optional.of(new Observation(rows.getLong(1), rows.getLong(2),
                        Duration.of(rows.getLong(3), ChronoUnit.MICROS),
                        Duration.of(rows.getLong(4), ChronoUnit.MICROS)));
            }
        }
    }

    private static void bindOwner(PreparedStatement statement, OwnershipStore.Fence owner) throws SQLException {
        statement.setBytes(1, OwnershipStore.id(owner.stream()));
        statement.setLong(2, owner.epoch());
        statement.setBytes(3, OwnershipStore.id(owner.session()));
    }
}
