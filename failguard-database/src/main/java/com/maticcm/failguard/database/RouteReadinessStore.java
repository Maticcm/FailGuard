package com.maticcm.failguard.database;

import com.maticcm.failguard.database.OwnershipStore.Fence;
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
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/** A recovered backend's attestation for a specific committed head and Velocity process. */
public final class RouteReadinessStore {
    private static final byte[] DOMAIN = "FailGuard route readiness v1\0".getBytes(StandardCharsets.US_ASCII);
    private static final String FIND = """
            SELECT operation_id, tick, digest, signature FROM failguard_route_readiness_v1
            WHERE stream_id = ? AND ownership_epoch = ? AND owner_session = ? AND proxy_session = ?
            """;
    private static final String INSERT = """
            INSERT INTO failguard_route_readiness_v1
                (stream_id, ownership_epoch, owner_session, proxy_session, operation_id, tick, digest, signature)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """;

    public record Proof(Fence owner, UUID proxySession, UUID operation, long tick, byte[] digest, byte[] signature) {
        public Proof {
            Objects.requireNonNull(owner);
            Objects.requireNonNull(proxySession);
            Objects.requireNonNull(operation);
            if (tick <= 0 || digest.length != DurabilityReceipt.DIGEST_BYTES
                    || signature.length != DurabilityReceipt.SIGNATURE_BYTES) {
                throw new IllegalArgumentException("Invalid route readiness proof");
            }
            digest = digest.clone();
            signature = signature.clone();
        }

        @Override
        public byte[] digest() {
            return digest.clone();
        }

        @Override
        public byte[] signature() {
            return signature.clone();
        }
    }

    private final OwnershipStore ownership;
    private final ProxyBootStore boots;
    private final UUID proxySession;
    private final PublicKey backendKey;

    public RouteReadinessStore(DataSource source, UUID proxySession, PublicKey backendKey, PublicKey proxyKey) {
        ownership = new OwnershipStore(Objects.requireNonNull(source));
        boots = new ProxyBootStore(source, proxyKey);
        this.proxySession = Objects.requireNonNull(proxySession);
        this.backendKey = Objects.requireNonNull(backendKey);
    }

    /** Call only after restoring and checking the local checkpoint, with local admission fenced. */
    public static Proof sign(Fence owner, UUID proxySession, TickMutation checkpoint, PrivateKey key)
            throws GeneralSecurityException {
        if (!owner.stream().equals(checkpoint.stream()) || checkpoint.epoch() >= owner.epoch()) {
            throw new IllegalArgumentException("Expected a checkpoint from a prior owner of this stream");
        }
        byte[] digest = DurabilityReceipt.digestOf(checkpoint);
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(key);
        signer.update(message(owner, proxySession, checkpoint.operation(), checkpoint.tick(), digest));
        return new Proof(owner, proxySession, checkpoint.operation(), checkpoint.tick(), digest, signer.sign());
    }

    public void publish(Proof proof) throws SQLException {
        if (!verifies(proof)) {
            throw new IllegalArgumentException("Readiness was not signed for the expected proxy and backend");
        }
        Fence owner = proof.owner();
        byte[] stream = OwnershipStore.id(owner.stream());
        ownership.inTransaction(connection -> {
            OwnershipStore.lockEpoch(connection, stream);
            if (!matchesBoot(connection, owner.stream())
                    || OwnershipStore.currentLocked(connection, owner.stream(), stream).filter(owner::equals).isEmpty()
                    || !matchesHead(connection, proof)) {
                throw new IllegalStateException("Readiness does not match the live proxy, owner and commit head");
            }
            Proof existing = find(connection, owner);
            if (existing != null) {
                if (!sameProof(existing, proof)) {
                    throw new IllegalStateException("Conflicting readiness for this serving epoch");
                }
                return null;
            }
            try (var insert = OwnershipStore.statement(connection, INSERT)) {
                bindScope(insert, owner);
                insert.setBytes(5, OwnershipStore.id(proof.operation()));
                insert.setLong(6, proof.tick());
                insert.setBytes(7, proof.digest());
                insert.setBytes(8, proof.signature());
                insert.executeUpdate();
            }
            return null;
        });
    }

    /** Verify the current signed boot, live ownership and exact head together. */
    public Optional<Proof> current(UUID stream) throws SQLException {
        byte[] streamId = OwnershipStore.id(stream);
        return ownership.inTransaction(connection -> {
            OwnershipStore.lockEpoch(connection, streamId);
            var owner = OwnershipStore.currentLocked(connection, stream, streamId);
            if (owner.isEmpty() || !matchesBoot(connection, stream)) {
                return Optional.empty();
            }
            Proof proof = find(connection, owner.orElseThrow());
            return proof != null && verifies(proof) && matchesHead(connection, proof)
                    ? Optional.of(proof) : Optional.empty();
        });
    }

    /** Resolve an ambiguous publish only while the identical proof is still eligible. */
    public boolean isCurrent(Proof proof) throws SQLException {
        return current(proof.owner().stream()).filter(stored -> sameProof(stored, proof)).isPresent();
    }

    private boolean matchesBoot(Connection connection, UUID stream) throws SQLException {
        var boot = boots.readVerified(connection, stream);
        return boot == null || boot.session().equals(proxySession);
    }

    private boolean verifies(Proof proof) throws SQLException {
        if (!proxySession.equals(proof.proxySession())) {
            return false;
        }
        try {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(backendKey);
            verifier.update(message(proof.owner(), proxySession, proof.operation(), proof.tick(), proof.digest()));
            return verifier.verify(proof.signature());
        } catch (GeneralSecurityException failure) {
            throw new SQLException("Could not verify the recovered backend", failure);
        }
    }

    private Proof find(Connection connection, Fence owner) throws SQLException {
        try (var query = OwnershipStore.statement(connection, FIND)) {
            bindScope(query, owner);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                var operation = ByteBuffer.wrap(rows.getBytes(1));
                return new Proof(owner, proxySession, new UUID(operation.getLong(), operation.getLong()),
                        rows.getLong(2), rows.getBytes(3), rows.getBytes(4));
            }
        }
    }

    private void bindScope(java.sql.PreparedStatement statement, Fence owner) throws SQLException {
        statement.setBytes(1, OwnershipStore.id(owner.stream()));
        statement.setLong(2, owner.epoch());
        statement.setBytes(3, OwnershipStore.id(owner.session()));
        statement.setBytes(4, OwnershipStore.id(proxySession));
    }

    private static boolean matchesHead(Connection connection, Proof proof) throws SQLException {
        return CommitStore.matchesHead(connection, proof.owner().stream(), proof.tick(), proof.operation(), proof.digest());
    }

    private static boolean sameProof(Proof first, Proof second) {
        return first.owner().equals(second.owner()) && first.proxySession().equals(second.proxySession())
                && first.operation().equals(second.operation()) && first.tick() == second.tick()
                && Arrays.equals(first.digest(), second.digest()) && Arrays.equals(first.signature(), second.signature());
    }

    private static byte[] message(Fence owner, UUID proxy, UUID operation, long tick, byte[] digest) {
        return ByteBuffer.allocate(DOMAIN.length + 4 * 16 + 2 * Long.BYTES + DurabilityReceipt.DIGEST_BYTES)
                .put(DOMAIN).put(OwnershipStore.id(owner.stream())).putLong(owner.epoch())
                .put(OwnershipStore.id(owner.session())).put(OwnershipStore.id(proxy))
                .put(OwnershipStore.id(operation)).putLong(tick).put(digest).array();
    }
}
