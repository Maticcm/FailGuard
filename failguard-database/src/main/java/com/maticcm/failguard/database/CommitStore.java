package com.maticcm.failguard.database;

import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.storage.DurabilityReceipt;
import com.maticcm.failguard.storage.TickMutation;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;

/** Serializes commit markers with lease changes on the authoritative MariaDB writer. */
public final class CommitStore {
    private static final String FIND = """
            SELECT ownership_epoch, tick, parent_tick, digest FROM failguard_commit_v1
            WHERE stream_id = ? AND operation_id = ?
            """;
    private static final String HEAD = """
            SELECT tick FROM failguard_commit_v1 WHERE stream_id = ? ORDER BY tick DESC LIMIT 1
            """;
    private static final String INSERT = """
            INSERT INTO failguard_commit_v1
                (stream_id, operation_id, ownership_epoch, tick, parent_tick, digest)
            VALUES (?, ?, ?, ?, ?, ?)
            """;

    public enum Outcome { COMMITTED, ABSENT, CONFLICT }

    private final OwnershipStore ownership;
    private final PublicKey standbyKey;

    public CommitStore(DataSource source, PublicKey standbyKey) {
        ownership = new OwnershipStore(source);
        this.standbyKey = Objects.requireNonNull(standbyKey);
    }

    /**
     * A returned success is a SQL decision. Packet release also requires an independently checked
     * sink-side serving fence. If JDBC throws, reconcile using decide() on a fresh connection.
     */
    public void commit(Fence owner, TickMutation mutation, DurabilityReceipt receipt)
            throws SQLException, GeneralSecurityException {
        if (!owner.stream().equals(mutation.stream()) || owner.epoch() != mutation.epoch()
                || !receipt.verifies(mutation, standbyKey)) {
            throw new IllegalArgumentException("Mutation does not match the fence or standby receipt");
        }
        byte[] stream = OwnershipStore.id(mutation.stream());
        byte[] operation = OwnershipStore.id(mutation.operation());
        byte[] digest = receipt.digest();
        ownership.inTransaction(connection -> {
            OwnershipStore.lockEpoch(connection, stream);
            var active = OwnershipStore.currentLocked(connection, owner.stream(), stream);
            if (active.isEmpty() || !active.get().equals(owner)) {
                throw new IllegalStateException("Commit attempted without current ownership");
            }
            var known = find(connection, mutation, digest, stream, operation);
            if (known == Outcome.CONFLICT) {
                throw new IllegalStateException("Operation identity conflicts with the committed marker");
            }
            if (known == Outcome.COMMITTED) {
                return null;
            }
            if (latest(connection, stream) != mutation.parent()) {
                throw new IllegalStateException("Mutation does not extend the committed head");
            }
            try (var insert = OwnershipStore.statement(connection, INSERT)) {
                insert.setBytes(1, stream);
                insert.setBytes(2, operation);
                insert.setLong(3, mutation.epoch());
                insert.setLong(4, mutation.tick());
                insert.setLong(5, mutation.parent());
                insert.setBytes(6, digest);
                insert.executeUpdate();
            }
            return null;
        });
    }

    public Outcome decide(TickMutation mutation) throws SQLException {
        byte[] stream = OwnershipStore.id(mutation.stream());
        byte[] operation = OwnershipStore.id(mutation.operation());
        byte[] digest = DurabilityReceipt.digestOf(mutation);
        return ownership.inTransaction(connection -> {
            OwnershipStore.lockEpoch(connection, stream);
            return find(connection, mutation, digest, stream, operation);
        });
    }

    public long head(UUID streamId) throws SQLException {
        byte[] stream = OwnershipStore.id(streamId);
        return ownership.inTransaction(connection -> {
            OwnershipStore.lockEpoch(connection, stream);
            return latest(connection, stream);
        });
    }

    private static Outcome find(Connection connection, TickMutation mutation, byte[] digest,
                                byte[] stream, byte[] operation) throws SQLException {
        try (var query = OwnershipStore.statement(connection, FIND)) {
            query.setBytes(1, stream);
            query.setBytes(2, operation);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) {
                    return Outcome.ABSENT;
                }
                boolean matches = rows.getLong(1) == mutation.epoch() && rows.getLong(2) == mutation.tick()
                        && rows.getLong(3) == mutation.parent() && MessageDigest.isEqual(rows.getBytes(4), digest);
                return matches ? Outcome.COMMITTED : Outcome.CONFLICT;
            }
        }
    }

    private static long latest(Connection connection, byte[] stream) throws SQLException {
        try (var query = OwnershipStore.statement(connection, HEAD)) {
            query.setBytes(1, stream);
            try (var rows = query.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0L;
            }
        }
    }
}
