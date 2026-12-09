package com.maticcm.failguard.database;

import com.maticcm.failguard.database.OwnershipStore.Fence;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/** Durable proof supplied by the proxy after it has permanently withdrawn the old route. */
public final class RouteClosureStore {
    private static final byte[] DOMAIN = "FailGuard route closure v1\0".getBytes(StandardCharsets.US_ASCII);
    private static final int SIGNATURE_BYTES = 64;
    private static final String FIND = """
            SELECT owner_session, proxy_session, signature FROM failguard_route_closure_v1
            WHERE stream_id = ? AND ownership_epoch = ?
            """;
    private static final String INSERT = """
            INSERT INTO failguard_route_closure_v1 (stream_id, ownership_epoch, owner_session, proxy_session, signature)
            VALUES (?, ?, ?, ?, ?)
            """;

    public record Proof(Fence owner, UUID proxySession, byte[] signature) {
        public Proof {
            Objects.requireNonNull(owner);
            Objects.requireNonNull(proxySession);
            if (signature.length != SIGNATURE_BYTES) {
                throw new IllegalArgumentException("Expected an Ed25519 signature");
            }
            signature = signature.clone();
        }

        @Override
        public byte[] signature() {
            return signature.clone();
        }
    }

    private final OwnershipStore ownership;
    private final UUID proxySession;
    private final PublicKey proxyKey;

    public RouteClosureStore(DataSource source, UUID proxySession, PublicKey proxyKey) {
        ownership = new OwnershipStore(Objects.requireNonNull(source));
        this.proxySession = Objects.requireNonNull(proxySession);
        this.proxyKey = Objects.requireNonNull(proxyKey);
    }

    /** The proxy calls this only after its old route can no longer reach the client. */
    public static Proof sign(Fence owner, UUID proxySession, PrivateKey key) throws GeneralSecurityException {
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(key);
        signer.update(message(owner, proxySession));
        return new Proof(owner, proxySession, signer.sign());
    }

    /** Publishing the same closure again is safe while its epoch is current. */
    public void publish(Proof proof) throws SQLException {
        if (!verifies(proof)) {
            throw new IllegalArgumentException("Closure was not signed by the expected proxy session");
        }
        Fence owner = proof.owner();
        byte[] stream = OwnershipStore.id(owner.stream());
        ownership.inTransaction(connection -> {
            if (OwnershipStore.lockEpoch(connection, stream) != owner.epoch()
                    || !OwnershipStore.hasRecordedOwner(connection, owner)) {
                throw new IllegalStateException("Closure does not match the recorded owner");
            }
            Proof existing = find(connection, owner.stream(), owner.epoch());
            if (existing != null) {
                if (!sameProof(existing, proof)) {
                    throw new IllegalStateException("Conflicting route closure");
                }
                return null;
            }
            try (var insert = OwnershipStore.statement(connection, INSERT)) {
                insert.setBytes(1, stream);
                insert.setLong(2, owner.epoch());
                insert.setBytes(3, OwnershipStore.id(owner.session()));
                insert.setBytes(4, OwnershipStore.id(proxySession));
                insert.setBytes(5, proof.signature());
                insert.executeUpdate();
            }
            return null;
        });
    }

    /** Resolves publication when the reply is lost, including after a replacement has acquired ownership. */
    public boolean hasPublished(Proof proof) throws SQLException {
        return verifies(proof) && ownership.inTransaction(connection -> {
            var stored = find(connection, proof.owner().stream(), proof.owner().epoch());
            return stored != null && sameProof(stored, proof);
        });
    }

    /** A readiness hint. The acquisition must still serialize with proof verification. */
    public boolean isClosed(UUID stream, long epoch) throws SQLException {
        return ownership.inTransaction(connection -> OwnershipStore.lockEpoch(connection, OwnershipStore.id(stream)) == epoch
                && hasVerifiedClosure(connection, stream, epoch));
    }

    /** Acquire only if the previous route was closed and the previous lease is eligible for replacement. */
    public Optional<Fence> tryAcquireAfterClose(UUID stream, UUID replacementSession, long expectedEpoch, Duration ttl)
            throws SQLException {
        return ownership.tryAcquire(stream, replacementSession, expectedEpoch, ttl,
                connection -> hasVerifiedClosure(connection, stream, expectedEpoch));
    }

    private boolean hasVerifiedClosure(Connection connection, UUID stream, long epoch) throws SQLException {
        Proof proof = find(connection, stream, epoch);
        return proof != null && verifies(proof) && OwnershipStore.hasRecordedOwner(connection, proof.owner());
    }

    /** Any recorded closure prevents a new release, including a malformed receipt. */
    static boolean hasStoredClosure(Connection connection, UUID stream, long epoch) throws SQLException {
        try (var query = OwnershipStore.statement(connection, FIND)) {
            query.setBytes(1, OwnershipStore.id(stream));
            query.setLong(2, epoch);
            try (var rows = query.executeQuery()) {
                return rows.next();
            }
        }
    }

    private boolean verifies(Proof proof) throws SQLException {
        if (!proxySession.equals(proof.proxySession())) {
            return false;
        }
        try {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(proxyKey);
            verifier.update(message(proof.owner(), proxySession));
            return verifier.verify(proof.signature());
        } catch (GeneralSecurityException failure) {
            throw new SQLException("Could not verify the proxy route closure", failure);
        }
    }

    private static Proof find(Connection connection, UUID stream, long epoch) throws SQLException {
        try (var query = OwnershipStore.statement(connection, FIND)) {
            query.setBytes(1, OwnershipStore.id(stream));
            query.setLong(2, epoch);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                return new Proof(new Fence(stream, readId(rows.getBytes(1)), epoch),
                        readId(rows.getBytes(2)), rows.getBytes(3));
            }
        }
    }

    private static UUID readId(byte[] bytes) {
        var buffer = ByteBuffer.wrap(bytes);
        return new UUID(buffer.getLong(), buffer.getLong());
    }

    private static boolean sameProof(Proof first, Proof second) {
        return first.owner().equals(second.owner()) && first.proxySession().equals(second.proxySession())
                && Arrays.equals(first.signature(), second.signature());
    }

    private static byte[] message(Fence owner, UUID proxySession) {
        return ByteBuffer.allocate(DOMAIN.length + 3 * 16 + Long.BYTES)
                .put(DOMAIN).put(OwnershipStore.id(owner.stream())).putLong(owner.epoch())
                .put(OwnershipStore.id(owner.session())).put(OwnershipStore.id(proxySession)).array();
    }
}
