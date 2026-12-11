package com.maticcm.failguard.database;

import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.storage.CommittedHead;
import com.maticcm.failguard.storage.DurabilityReceipt;
import com.maticcm.failguard.storage.TickMutation;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/** Durable permission from the proxy to deliver the current owner's exact committed operation. */
public final class RouteReleaseStore {
    private static final byte[] DOMAIN = "FailGuard route release v1\0".getBytes(StandardCharsets.US_ASCII);
    private static final String FIND = """
            SELECT signature FROM failguard_release_permit_v1
            WHERE stream_id = ? AND operation_id = ? AND proxy_session = ?
            """;
    private static final String INSERT = """
            INSERT INTO failguard_release_permit_v1 (stream_id, operation_id, proxy_session, signature)
            VALUES (?, ?, ?, ?)
            """;

    private final OwnershipStore ownership;
    private final ProxyBootStore boots;
    private final UUID proxySession;
    private final PublicKey proxyKey;

    public RouteReleaseStore(DataSource source, UUID proxySession, PublicKey proxyKey) {
        ownership = new OwnershipStore(Objects.requireNonNull(source));
        boots = new ProxyBootStore(source, proxyKey);
        this.proxySession = Objects.requireNonNull(proxySession);
        this.proxyKey = Objects.requireNonNull(proxyKey);
    }

    /** A proxy may call this while its independent frontend fence still admits this owner. */
    public boolean grantCurrentHead(Fence owner, PrivateKey key) throws SQLException {
        return grantCurrentHead(owner, key, Optional.empty()).isPresent();
    }

    /** Returns the exact head granted in the locked transaction. A previous grant requires its next sequence. */
    public Optional<CommittedHead> grantCurrentHead(Fence owner, PrivateKey key, Optional<CommittedHead> previous)
            throws SQLException {
        return ownership.inTransaction(connection -> {
            if (!eligible(connection, owner)) {
                return Optional.empty();
            }
            var head = CommitStore.readHead(connection, owner.stream());
            if (head == null || head.epoch() != owner.epoch()) {
                return Optional.empty();
            }
            if (previous.isPresent()) {
                var prior = previous.get();
                if (head.tick() - prior.tick() != 1 || !hasSignedHead(connection, owner, prior)) {
                    return Optional.empty();
                }
            }
            byte[] message = message(owner, head.operation(), head.tick(), head.digest());
            byte[] stored = find(connection, owner.stream(), head.operation());
            if (stored != null) {
                if (!verifies(message, stored)) {
                    throw new IllegalStateException("Conflicting release permit");
                }
                return Optional.of(head);
            }
            byte[] signed = sign(message, key);
            if (!verifies(message, signed)) {
                throw new IllegalArgumentException("Release key does not match the pinned proxy");
            }
            try (var insert = OwnershipStore.statement(connection, INSERT)) {
                bind(insert, owner.stream(), head.operation());
                insert.setBytes(4, signed);
                insert.executeUpdate();
            }
            return Optional.of(head);
        });
    }

    /** Read back a release permit with the current lease, route closure and commit head under one lock. */
    public boolean allows(Fence owner, TickMutation mutation) throws SQLException {
        if (!owner.stream().equals(mutation.stream()) || owner.epoch() != mutation.epoch()) {
            return false;
        }
        byte[] digest = DurabilityReceipt.digestOf(mutation);
        return ownership.inTransaction(connection -> {
            if (!eligible(connection, owner)
                    || !CommitStore.matchesHead(connection, owner.stream(), mutation.tick(), mutation.operation(), digest)) {
                return false;
            }
            byte[] signed = find(connection, owner.stream(), mutation.operation());
            return signed != null && verifies(message(owner, mutation.operation(), mutation.tick(), digest), signed);
        });
    }

    private boolean eligible(Connection connection, Fence owner) throws SQLException {
        byte[] stream = OwnershipStore.id(owner.stream());
        if (OwnershipStore.lockEpoch(connection, stream) != owner.epoch()
                || OwnershipStore.currentLocked(connection, owner.stream(), stream).filter(owner::equals).isEmpty()
                || RouteClosureStore.hasStoredClosure(connection, owner.stream(), owner.epoch())) {
            return false;
        }
        var boot = boots.readVerified(connection, owner.stream());
        // A successor boot can serve its verified recovered checkpoint in this profile.
        return (boot == null || (boot.generation() == 1 && boot.session().equals(proxySession)))
                && !RouteSuccessorStore.hasStoredClosure(connection, owner);
    }

    /** Verifies the predecessor's recorded permit for an exact head without granting current authority. */
    boolean hasSignedHead(Connection connection, Fence owner, CommittedHead head) throws SQLException {
        if (!head.stream().equals(owner.stream()) || head.epoch() != owner.epoch()) {
            return false;
        }
        byte[] signature = find(connection, owner.stream(), head.operation());
        return signature != null && verifies(message(owner, head.operation(), head.tick(), head.digest()), signature);
    }

    /** Caller holds the ownership lock. Any recorded permit precludes an unreleased-head closure. */
    static boolean hasRecordedPermit(Connection connection, CommittedHead head) throws SQLException {
        try (var query = OwnershipStore.statement(connection, """
                SELECT 1 FROM failguard_release_permit_v1 WHERE stream_id = ? AND operation_id = ? LIMIT 1
                """)) {
            query.setBytes(1, OwnershipStore.id(head.stream()));
            query.setBytes(2, OwnershipStore.id(head.operation()));
            try (var rows = query.executeQuery()) {
                return rows.next();
            }
        }
    }

    private byte[] find(Connection connection, UUID stream, UUID operation) throws SQLException {
        try (var query = OwnershipStore.statement(connection, FIND)) {
            bind(query, stream, operation);
            try (var rows = query.executeQuery()) {
                return rows.next() ? rows.getBytes(1) : null;
            }
        }
    }

    private void bind(java.sql.PreparedStatement statement, UUID stream, UUID operation) throws SQLException {
        statement.setBytes(1, OwnershipStore.id(stream));
        statement.setBytes(2, OwnershipStore.id(operation));
        statement.setBytes(3, OwnershipStore.id(proxySession));
    }

    private static byte[] sign(byte[] message, PrivateKey key) throws SQLException {
        try {
            var signer = Signature.getInstance("Ed25519");
            signer.initSign(key);
            signer.update(message);
            return signer.sign();
        } catch (GeneralSecurityException error) {
            throw new SQLException("Could not sign release permit", error);
        }
    }

    private boolean verifies(byte[] message, byte[] signature) throws SQLException {
        try {
            var verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(proxyKey);
            verifier.update(message);
            return verifier.verify(signature);
        } catch (GeneralSecurityException error) {
            throw new SQLException("Could not verify release permit", error);
        }
    }

    private byte[] message(Fence owner, UUID operation, long tick, byte[] digest) {
        return ByteBuffer.allocate(DOMAIN.length + 4 * 16 + 2 * Long.BYTES + DurabilityReceipt.DIGEST_BYTES)
                .put(DOMAIN).put(OwnershipStore.id(owner.stream())).putLong(owner.epoch())
                .put(OwnershipStore.id(owner.session())).put(OwnershipStore.id(proxySession))
                .put(OwnershipStore.id(operation)).putLong(tick).put(digest).array();
    }
}
