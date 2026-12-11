package com.maticcm.failguard.database;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/** Signed boot succession for a proxy with verified exclusive custody on its host. */
public final class ProxyBootStore {
    private static final byte[] DOMAIN = "FailGuard proxy boot v1\0".getBytes(StandardCharsets.US_ASCII);
    private static final int SIGNATURE_BYTES = 64;
    private static final String FIND = """
            SELECT boot_generation, predecessor_session, proxy_session, signature
            FROM failguard_proxy_boot_v1 WHERE stream_id = ?
            ORDER BY boot_generation DESC LIMIT 1
            """;
    private static final String FIND_GENERATION = """
            SELECT boot_generation, predecessor_session, proxy_session, signature
            FROM failguard_proxy_boot_v1 WHERE stream_id = ? AND boot_generation = ?
            """;
    private static final String RECORD = """
            INSERT INTO failguard_proxy_boot_v1 (stream_id, boot_generation, predecessor_session, proxy_session, signature)
            VALUES (?, ?, ?, ?, ?)
            """;

    public record Proof(UUID stream, long generation, UUID predecessor, UUID session, byte[] signature) {
        public Proof {
            Objects.requireNonNull(stream);
            Objects.requireNonNull(predecessor);
            Objects.requireNonNull(session);
            if (generation <= 0 || (generation == 1) != predecessor.equals(session)
                    || signature.length != SIGNATURE_BYTES) {
                throw new IllegalArgumentException("Invalid proxy boot proof");
            }
            signature = signature.clone();
        }

        @Override
        public byte[] signature() {
            return signature.clone();
        }
    }

    private final OwnershipStore ownership;
    private final PublicKey proxyKey;

    public ProxyBootStore(DataSource source, PublicKey proxyKey) {
        ownership = new OwnershipStore(source);
        this.proxyKey = Objects.requireNonNull(proxyKey);
    }

    /** The caller must hold exclusive custody for the entire lifetime of its frontend routes. */
    public Proof claim(UUID stream, UUID session, Optional<UUID> expectedPredecessor, PrivateKey key)
            throws SQLException {
        Objects.requireNonNull(session);
        Objects.requireNonNull(expectedPredecessor);
        if (expectedPredecessor.filter(session::equals).isPresent()) {
            throw new IllegalStateException("A replacement proxy boot requires a fresh session");
        }
        byte[] streamBytes = OwnershipStore.id(stream);
        return ownership.inTransaction(connection -> {
            OwnershipStore.lockEpoch(connection, streamBytes);
            var current = readVerified(connection, stream);
            if (current != null && current.session().equals(session)
                    && current.predecessor().equals(expectedPredecessor.orElse(session))) {
                return current;
            }
            var previousSession = Optional.ofNullable(current).map(Proof::session);
            if (!previousSession.equals(expectedPredecessor)) {
                throw new IllegalStateException("Proxy boot predecessor changed");
            }
            if (current != null && current.generation() == Long.MAX_VALUE) {
                throw new IllegalStateException("Proxy boot generation exhausted");
            }
            long generation = current == null ? 1 : current.generation() + 1;
            UUID predecessor = previousSession.orElse(session);
            var proof = new Proof(stream, generation, predecessor, session,
                    sign(stream, generation, predecessor, session, key));
            if (!verifies(proof)) {
                throw new IllegalArgumentException("Proxy boot key does not match the pinned identity");
            }
            try (var record = OwnershipStore.statement(connection, RECORD)) {
                record.setBytes(1, streamBytes);
                record.setLong(2, generation);
                record.setBytes(3, OwnershipStore.id(predecessor));
                record.setBytes(4, OwnershipStore.id(session));
                record.setBytes(5, proof.signature());
                record.executeUpdate();
            }
            return proof;
        });
    }

    public Optional<Proof> current(UUID stream) throws SQLException {
        return ownership.inTransaction(connection -> {
            OwnershipStore.lockEpoch(connection, OwnershipStore.id(stream));
            return Optional.ofNullable(readVerified(connection, stream));
        });
    }

    /** Returns the authenticated historical generation for a bounded recovery decision. */
    public Optional<Proof> generation(UUID stream, long generation) throws SQLException {
        return ownership.inTransaction(connection -> {
            OwnershipStore.lockEpoch(connection, OwnershipStore.id(stream));
            return Optional.ofNullable(readVerified(connection, stream, generation));
        });
    }

    Proof readVerified(Connection connection, UUID stream) throws SQLException {
        try (var query = OwnershipStore.statement(connection, FIND)) {
            query.setBytes(1, OwnershipStore.id(stream));
            return readProof(query, stream);
        }
    }

    Proof readVerified(Connection connection, UUID stream, long generation) throws SQLException {
        try (var query = OwnershipStore.statement(connection, FIND_GENERATION)) {
            query.setBytes(1, OwnershipStore.id(stream));
            query.setLong(2, generation);
            return readProof(query, stream);
        }
    }

    private Proof readProof(PreparedStatement query, UUID stream) throws SQLException {
        try (var rows = query.executeQuery()) {
            if (!rows.next()) {
                return null;
            }
            var proof = new Proof(stream, rows.getLong(1), readId(rows.getBytes(2)),
                    readId(rows.getBytes(3)), rows.getBytes(4));
            if (!verifies(proof)) {
                throw new IllegalStateException("Stored proxy boot proof does not match the pinned identity");
            }
            return proof;
        }
    }

    private static byte[] sign(UUID stream, long generation, UUID predecessor, UUID session, PrivateKey key)
            throws SQLException {
        try {
            var signer = Signature.getInstance("Ed25519");
            signer.initSign(key);
            signer.update(message(stream, generation, predecessor, session));
            return signer.sign();
        } catch (GeneralSecurityException error) {
            throw new SQLException("Could not sign proxy boot proof", error);
        }
    }

    private boolean verifies(Proof proof) throws SQLException {
        try {
            var verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(proxyKey);
            verifier.update(message(proof.stream(), proof.generation(), proof.predecessor(), proof.session()));
            return verifier.verify(proof.signature());
        } catch (GeneralSecurityException error) {
            throw new SQLException("Could not verify proxy boot proof", error);
        }
    }

    private static byte[] message(UUID stream, long generation, UUID predecessor, UUID session) {
        return ByteBuffer.allocate(DOMAIN.length + Long.BYTES + 3 * 16)
                .put(DOMAIN).put(OwnershipStore.id(stream)).putLong(generation)
                .put(OwnershipStore.id(predecessor)).put(OwnershipStore.id(session)).array();
    }

    private static UUID readId(byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        return new UUID(buffer.getLong(), buffer.getLong());
    }
}
