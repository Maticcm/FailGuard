package com.maticcm.failguard.database;

import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/** Database-side authority. A successful response is not a fence for external sinks. */
public final class OwnershipStore {
    private static final String LOCK = """
            SELECT ownership_epoch FROM failguard_ownership_v1 WHERE stream_id = ? FOR UPDATE
            """;
    private static final String ACQUIRE = """
            UPDATE failguard_ownership_v1
            SET owner_session = ?, ownership_epoch = ownership_epoch + 1,
                lease_until = DATE_ADD(UTC_TIMESTAMP(6), INTERVAL ? MICROSECOND)
            WHERE stream_id = ? AND (lease_until IS NULL OR lease_until <= UTC_TIMESTAMP(6))
            """;
    private static final String RENEW = """
            UPDATE failguard_ownership_v1 SET lease_until = DATE_ADD(UTC_TIMESTAMP(6), INTERVAL ? MICROSECOND)
            WHERE stream_id = ? AND owner_session = ? AND ownership_epoch = ?
                AND lease_until > UTC_TIMESTAMP(6)
            """;
    private static final String CURRENT = """
            SELECT owner_session, ownership_epoch FROM failguard_ownership_v1
            WHERE stream_id = ? AND lease_until > UTC_TIMESTAMP(6)
            """;
    private static final String RECORDED_SESSION = """
            SELECT owner_session, ownership_epoch FROM failguard_ownership_v1 WHERE stream_id = ?
            """;
    private static final int TIMEOUT_SECONDS = 5;

    public record Fence(UUID stream, UUID session, long epoch) {
        public Fence {
            Objects.requireNonNull(stream);
            Objects.requireNonNull(session);
            if (epoch <= 0) {
                throw new IllegalArgumentException("Expected a positive ownership epoch");
            }
        }
    }

    private final DataSource source;

    public OwnershipStore(DataSource source) {
        this.source = Objects.requireNonNull(source);
    }

    /** expectedEpoch binds an acquisition to the prepared candidate's observed ownership generation. */
    public Optional<Fence> tryAcquire(UUID stream, UUID session, long expectedEpoch, Duration ttl)
            throws SQLException {
        return tryAcquire(stream, session, expectedEpoch, ttl, ignored -> true);
    }

    Optional<Fence> tryAcquire(UUID stream, UUID session, long expectedEpoch, Duration ttl,
                               Transaction<Boolean> guard) throws SQLException {
        long micros = leaseMicros(ttl);
        byte[] streamBytes = id(stream);
        byte[] sessionBytes = id(session);
        return inTransaction(connection -> {
            long actualEpoch = lockEpoch(connection, streamBytes);
            if (expectedEpoch != actualEpoch || !guard.run(connection)) {
                return Optional.empty();
            }
            if (actualEpoch == Long.MAX_VALUE) {
                throw new SQLException("Ownership epoch exhausted");
            }
            try (var acquire = statement(connection, ACQUIRE)) {
                acquire.setBytes(1, sessionBytes);
                acquire.setLong(2, micros);
                acquire.setBytes(3, streamBytes);
                return acquire.executeUpdate() == 1
                        ? Optional.of(new Fence(stream, session, actualEpoch + 1)) : Optional.empty();
            }
        });
    }

    static boolean hasRecordedOwner(Connection connection, Fence expected) throws SQLException {
        return readOwner(connection, expected.stream(), id(expected.stream()), RECORDED_SESSION)
                .filter(expected::equals).isPresent();
    }

    public boolean renew(Fence fence, Duration ttl) throws SQLException {
        long micros = leaseMicros(ttl);
        byte[] stream = id(fence.stream());
        return inTransaction(connection -> {
            if (lockEpoch(connection, stream) != fence.epoch()) {
                return false;
            }
            try (var renew = statement(connection, RENEW)) {
                renew.setLong(1, micros);
                renew.setBytes(2, stream);
                renew.setBytes(3, id(fence.session()));
                renew.setLong(4, fence.epoch());
                return renew.executeUpdate() == 1;
            }
        });
    }

    /** Serializes with acquisitions and renewals for readback after an ambiguous response. */
    public Optional<Fence> current(UUID stream) throws SQLException {
        byte[] streamBytes = id(stream);
        return inTransaction(connection -> {
            lockEpoch(connection, streamBytes);
            return currentLocked(connection, stream, streamBytes);
        });
    }

    /** Returns the last recorded owner even after expiry, for authenticating shutdown evidence. */
    public Optional<Fence> recordedOwner(UUID stream) throws SQLException {
        byte[] streamBytes = id(stream);
        return inTransaction(connection -> {
            lockEpoch(connection, streamBytes);
            return readOwner(connection, stream, streamBytes, RECORDED_SESSION);
        });
    }

    static Optional<Fence> currentLocked(Connection connection, UUID stream, byte[] streamBytes) throws SQLException {
        return readOwner(connection, stream, streamBytes, CURRENT);
    }

    private static Optional<Fence> readOwner(Connection connection, UUID stream, byte[] streamBytes, String sql)
            throws SQLException {
        try (var select = statement(connection, sql)) {
            select.setBytes(1, streamBytes);
            try (var rows = select.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                byte[] recorded = rows.getBytes(1);
                if (recorded == null) {
                    return Optional.empty();
                }
                var session = ByteBuffer.wrap(recorded);
                return Optional.of(new Fence(stream, new UUID(session.getLong(), session.getLong()), rows.getLong(2)));
            }
        }
    }

    static long lockEpoch(Connection connection, byte[] stream) throws SQLException {
        // Sample database time in a separate statement after acquiring the row lock.
        try (var lock = statement(connection, LOCK)) {
            lock.setBytes(1, stream);
            try (var row = lock.executeQuery()) {
                if (!row.next()) {
                    throw new SQLException("Ownership stream is not provisioned");
                }
                return row.getLong(1);
            }
        }
    }

    static PreparedStatement statement(Connection connection, String sql) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        try {
            statement.setQueryTimeout(TIMEOUT_SECONDS);
            return statement;
        } catch (SQLException failure) {
            try {
                statement.close();
            } catch (SQLException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    private static long leaseMicros(Duration ttl) {
        if (ttl.compareTo(Duration.ofMillis(1)) < 0 || ttl.compareTo(Duration.ofMinutes(1)) > 0) {
            throw new IllegalArgumentException("Lease duration must be from 1 ms to 1 minute");
        }
        return ttl.toNanos() / 1000;
    }

    static byte[] id(UUID uuid) {
        return ByteBuffer.allocate(16).putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits()).array();
    }

    interface Transaction<T> {
        T run(Connection connection) throws SQLException;
    }

    <T> T inTransaction(Transaction<T> transaction) throws SQLException {
        try (var connection = source.getConnection()) {
            connection.setAutoCommit(false);
            try {
                T result = transaction.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException error) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    error.addSuppressed(rollbackError);
                }
                throw error;
            }
        }
    }
}
