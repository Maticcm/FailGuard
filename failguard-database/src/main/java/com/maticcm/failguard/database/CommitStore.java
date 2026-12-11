package com.maticcm.failguard.database;

import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.storage.CommittedHead;
import com.maticcm.failguard.storage.DurabilityReceipt;
import com.maticcm.failguard.storage.TickMutation;
import com.maticcm.failguard.storage.TickJournal;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/** Serializes commit markers with lease changes on the authoritative MariaDB writer. */
public final class CommitStore {
    private static final String FIND = """
            SELECT ownership_epoch, tick, parent_tick, digest FROM failguard_commit_v1
            WHERE stream_id = ? AND operation_id = ?
            """;
    private static final String HEAD = """
            SELECT tick, operation_id, digest, ownership_epoch FROM failguard_commit_v1
            WHERE stream_id = ? ORDER BY tick DESC LIMIT 1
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
            if (RouteClosureStore.hasStoredClosure(connection, owner.stream(), owner.epoch())
                    || RouteSuccessorStore.hasStoredClosure(connection, owner)) {
                throw new IllegalStateException("Commit attempted after its serving route was closed");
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

    /** Returns the authoritative reference at read time. Retention and admission require separate checks. */
    public Optional<CommittedHead> committedHead(UUID streamId) throws SQLException {
        return ownership.inTransaction(connection -> {
            OwnershipStore.lockEpoch(connection, OwnershipStore.id(streamId));
            return Optional.ofNullable(readHead(connection, streamId));
        });
    }

    /** Recheck a selected checkpoint and its replacement owner under the same ownership lock. */
    public boolean isCurrentHead(Fence owner, CommittedHead selected) throws SQLException {
        if (!owner.stream().equals(selected.stream()) || selected.epoch() >= owner.epoch()) {
            return false;
        }
        byte[] stream = OwnershipStore.id(owner.stream());
        return ownership.inTransaction(connection ->
                OwnershipStore.lockEpoch(connection, stream) == owner.epoch()
                        && OwnershipStore.currentLocked(connection, owner.stream(), stream).filter(owner::equals).isPresent()
                        && selected.equals(readHead(connection, owner.stream())));
    }

    /** Verifies the complete committed prefix from the trusted starting cut under replacement ownership. */
    public CommittedHead verifyRecoveryLineage(Fence owner, List<TickMutation> lineage) throws SQLException {
        if (lineage.isEmpty()) {
            throw new IllegalArgumentException("Recovery requires a committed lineage");
        }
        byte[] stream = OwnershipStore.id(owner.stream());
        return ownership.inTransaction(connection -> {
            OwnershipStore.lockEpoch(connection, stream);
            if (OwnershipStore.currentLocked(connection, owner.stream(), stream).filter(owner::equals).isEmpty()) {
                throw new IllegalStateException("Recovery lineage requires current replacement ownership");
            }
            long previous = 0;
            for (var mutation : lineage) {
                if (!owner.stream().equals(mutation.stream()) || mutation.epoch() >= owner.epoch()
                        || mutation.parent() != previous
                        || verifyRecord(connection, stream, mutation) != Outcome.COMMITTED) {
                    throw new IllegalStateException("Recovery lineage differs from authoritative commits");
                }
                previous = mutation.tick();
            }
            var head = readHead(connection, owner.stream());
            if (head == null || !head.matches(lineage.getLast())) {
                throw new IllegalStateException("Recovery lineage does not reach the authoritative head");
            }
            return head;
        });
    }

    /**
     * Reconcile a detached candidate journal after acquiring replacement ownership.
     * The caller must stop journal admission before this call and recheck serving authority
     * independently after applying the returned records.
     */
    public List<TickMutation> recover(Fence candidate, TickJournal journal) throws SQLException, IOException {
        if (!candidate.stream().equals(journal.stream())) {
            throw new IllegalArgumentException("Candidate journal belongs to another stream");
        }
        var pending = journal.pending().orElse(null);
        var replay = new ArrayList<>(journal.replayAfter(0));
        byte[] stream = OwnershipStore.id(candidate.stream());
        boolean commitPending = ownership.inTransaction(connection -> {
            OwnershipStore.lockEpoch(connection, stream);
            var active = OwnershipStore.currentLocked(connection, candidate.stream(), stream);
            if (active.isEmpty() || !active.get().equals(candidate)) {
                throw new IllegalStateException("Recovery requires current replacement ownership");
            }
            long head = 0;
            for (TickMutation record : replay) {
                if (record.parent() != head || verifyRecord(connection, stream, record) != Outcome.COMMITTED) {
                    throw new IllegalStateException("Candidate journal diverges from committed history");
                }
                head = record.tick();
            }
            var verdict = Outcome.ABSENT;
            if (pending != null) {
                if (pending.epoch() >= candidate.epoch()) {
                    throw new IllegalStateException("Pending operation still belongs to an eligible writer epoch");
                }
                verdict = verifyRecord(connection, stream, pending);
                if (pending.parent() != head || verdict == Outcome.CONFLICT) {
                    throw new IllegalStateException("Prepared record diverges from committed history");
                }
                if (verdict == Outcome.COMMITTED) {
                    head = pending.tick();
                }
            }
            if (latest(connection, stream) != head) {
                throw new IllegalStateException("Candidate journal is missing the authoritative commit head");
            }
            return verdict == Outcome.COMMITTED;
        });
        if (pending != null) {
            journal.recordDecision(pending.epoch(), pending.operation(),
                    commitPending ? TickJournal.State.COMMITTED : TickJournal.State.ABORTED);
            if (commitPending) {
                replay.add(pending);
            }
        }
        return List.copyOf(replay);
    }

    private static Outcome verifyRecord(Connection connection, byte[] stream, TickMutation mutation) throws SQLException {
        return find(connection, mutation, DurabilityReceipt.digestOf(mutation), stream,
                OwnershipStore.id(mutation.operation()));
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

    static boolean matchesHead(Connection connection, UUID stream, long tick, UUID operation, byte[] digest)
            throws SQLException {
        try (var query = OwnershipStore.statement(connection, HEAD)) {
            query.setBytes(1, OwnershipStore.id(stream));
            try (var rows = query.executeQuery()) {
                return rows.next() && rows.getLong(1) == tick
                        && MessageDigest.isEqual(rows.getBytes(2), OwnershipStore.id(operation))
                        && MessageDigest.isEqual(rows.getBytes(3), digest);
            }
        }
    }

    static CommittedHead readHead(Connection connection, UUID stream) throws SQLException {
        try (var query = OwnershipStore.statement(connection, HEAD)) {
            query.setBytes(1, OwnershipStore.id(stream));
            try (var rows = query.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                var operation = ByteBuffer.wrap(rows.getBytes(2));
                return new CommittedHead(stream, new UUID(operation.getLong(), operation.getLong()), rows.getLong(4), rows.getLong(1),
                        rows.getBytes(3));
            }
        }
    }
}
