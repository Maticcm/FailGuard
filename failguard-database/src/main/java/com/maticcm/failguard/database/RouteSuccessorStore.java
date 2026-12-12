package com.maticcm.failguard.database;

import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.storage.CommittedHead;
import com.maticcm.failguard.storage.DurabilityReceipt;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/** Records the closure of a predecessor's frontend after an exclusively held same-host proxy restart. */
public final class RouteSuccessorStore {
    public enum Recovery { PENDING, ALREADY_CLOSED, PUBLISHED }

    private enum ProofKind {
        DIRECT("FailGuard successor route close v1\0"),
        INTERRUPTED("FailGuard interrupted successor route close v1\0"),
        UNRELEASED("FailGuard unreleased successor route close v1\0");

        private final byte[] domain;

        ProofKind(String domain) {
            this.domain = domain.getBytes(StandardCharsets.US_ASCII);
        }
    }
    private static final String FIND = """
            SELECT owner_session, predecessor_session, successor_session, boot_generation,
                   operation_id, committed_tick, commit_digest, signature
            FROM failguard_proxy_successor_closure_v1 WHERE stream_id = ? AND ownership_epoch = ?
            """;
    private static final String INSERT = """
            INSERT INTO failguard_proxy_successor_closure_v1
                (stream_id, ownership_epoch, owner_session, predecessor_session, successor_session,
                 boot_generation, operation_id, committed_tick, commit_digest, signature)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private record Closure(Fence owner, UUID predecessor, UUID successor, long generation,
                           CommittedHead head, byte[] signature) {
    }

    private final OwnershipStore ownership;
    private final ProxyBootStore boots;
    private final RouteReleaseStore predecessorPermits;
    private final UUID predecessor;
    private final UUID successor;
    private final PublicKey proxyKey;
    private final ProofKind proofKind;

    public RouteSuccessorStore(DataSource source, UUID predecessor, UUID successor, PublicKey proxyKey) {
        this(source, predecessor, successor, proxyKey, ProofKind.DIRECT);
    }

    /**
     * The third boot can close the original boot's route once it holds exclusive same-host custody.
     * The second boot could not issue gameplay release permits and did not publish closure.
     */
    public static RouteSuccessorStore afterInterruptedSuccession(DataSource source, UUID servingBoot,
                                                                 UUID currentBoot, PublicKey proxyKey) {
        return new RouteSuccessorStore(source, servingBoot, currentBoot, proxyKey, ProofKind.INTERRUPTED);
    }

    /** The immediate successor must hold the original boot's exclusive same-host frontend custody. */
    public static RouteSuccessorStore afterUnreleasedCommit(DataSource source, UUID servingBoot,
                                                            UUID currentBoot, PublicKey proxyKey) {
        return new RouteSuccessorStore(source, servingBoot, currentBoot, proxyKey, ProofKind.UNRELEASED);
    }

    private RouteSuccessorStore(DataSource source, UUID predecessor, UUID successor, PublicKey proxyKey,
                                ProofKind proofKind) {
        ownership = new OwnershipStore(source);
        this.predecessor = Objects.requireNonNull(predecessor);
        this.successor = Objects.requireNonNull(successor);
        this.proxyKey = Objects.requireNonNull(proxyKey);
        this.proofKind = proofKind;
        if (predecessor.equals(successor)) {
            throw new IllegalArgumentException("Expected distinct proxy boots");
        }
        boots = new ProxyBootStore(source, proxyKey);
        predecessorPermits = new RouteReleaseStore(source, predecessor, proxyKey);
    }

    /**
     * Selects and publishes the first owner's closure under the stream lock. The caller must
     * hold exclusive same-host frontend custody for the current boot.
     */
    public static Recovery recover(DataSource source, Fence owner, UUID currentBoot, PublicKey proxyKey,
                                   PrivateKey key) throws SQLException {
        if (owner.epoch() != 1) {
            return Recovery.PENDING;
        }
        var ownership = new OwnershipStore(source);
        var boots = new ProxyBootStore(source, proxyKey);
        UUID stream = owner.stream();
        return ownership.inTransaction(connection -> {
            if (OwnershipStore.lockEpoch(connection, OwnershipStore.id(stream)) != owner.epoch()
                    || !OwnershipStore.hasRecordedOwner(connection, owner)) {
                return Recovery.PENDING;
            }
            var boot = boots.readVerified(connection, stream);
            if (boot == null || !boot.session().equals(currentBoot) || boot.generation() < 2 || boot.generation() > 3) {
                return Recovery.PENDING;
            }
            var serving = boots.readVerified(connection, stream, 1);
            if (serving == null) {
                return Recovery.PENDING;
            }
            UUID original = serving.session();
            if (RouteClosureStore.hasStoredClosure(connection, stream, owner.epoch())) {
                var originalClosure = new RouteClosureStore(source, original, proxyKey);
                return originalClosure.hasVerifiedClosure(connection, stream, owner.epoch())
                        ? Recovery.ALREADY_CLOSED : Recovery.PENDING;
            }
            var head = CommitStore.readHead(connection, stream);
            if (head == null || head.epoch() != owner.epoch()) {
                return Recovery.PENDING;
            }
            var selected = selectProof(source, proxyKey, connection, original, boot, head);
            var existing = find(connection, stream, owner.epoch());
            if (existing != null) {
                if (owner.equals(existing.owner()) && selected.matches(existing, boot, head, connection)) {
                    return Recovery.ALREADY_CLOSED;
                }
                if (boot.generation() == 3) {
                    var previous = new RouteSuccessorStore(source, original, boot.predecessor(), proxyKey);
                    if (previous.hasVerifiedEarlierClosure(connection, stream, owner.epoch(), currentBoot)) {
                        return Recovery.ALREADY_CLOSED;
                    }
                }
                return Recovery.PENDING;
            }
            if (!selected.matchesBoot(connection, boot) || !selected.matchesReleaseHistory(connection, owner, head)) {
                return Recovery.PENDING;
            }
            selected.insertSigned(connection, owner, boot, head, key);
            return Recovery.PUBLISHED;
        });
    }

    private static RouteSuccessorStore selectProof(DataSource source, PublicKey proxyKey, Connection connection,
                                                  UUID original, ProxyBootStore.Proof boot, CommittedHead head)
            throws SQLException {
        if (boot.generation() == 3) {
            return afterInterruptedSuccession(source, original, boot.session(), proxyKey);
        }
        return RouteReleaseStore.hasRecordedPermit(connection, head)
                ? new RouteSuccessorStore(source, original, boot.session(), proxyKey)
                : afterUnreleasedCommit(source, original, boot.session(), proxyKey);
    }

    /** The caller must hold exclusive custody and establish that the predecessor's frontend is closed. */
    public void publish(Fence owner, PrivateKey key) throws SQLException {
        ownership.inTransaction(connection -> {
            if (OwnershipStore.lockEpoch(connection, OwnershipStore.id(owner.stream())) != owner.epoch()
                    || !OwnershipStore.hasRecordedOwner(connection, owner)) {
                throw new IllegalStateException("Successor closure does not match the recorded owner");
            }
            var boot = boots.readVerified(connection, owner.stream());
            if (!matchesBoot(connection, boot)) {
                throw new IllegalStateException("Successor closure does not match the current signed boot");
            }
            var head = CommitStore.readHead(connection, owner.stream());
            if (head == null || head.epoch() != owner.epoch() || !matchesReleaseHistory(connection, owner, head)) {
                throw new IllegalStateException("Release history does not qualify the committed head for closure");
            }
            var existing = find(connection, owner.stream(), owner.epoch());
            if (existing != null) {
                if (!owner.equals(existing.owner()) || !matches(existing, boot, head, connection)) {
                    throw new IllegalStateException("Conflicting successor closure");
                }
                return null;
            }
            insertSigned(connection, owner, boot, head, key);
            return null;
        });
    }

    private void insertSigned(Connection connection, Fence owner, ProxyBootStore.Proof boot, CommittedHead head,
                              PrivateKey key) throws SQLException {
        byte[] signed = sign(message(owner, predecessor, successor, boot.generation(), head), key);
        var closure = new Closure(owner, predecessor, successor, boot.generation(), head, signed);
        if (!verifies(closure)) {
            throw new IllegalArgumentException("Successor closure key does not match the pinned identity");
        }
        insert(connection, closure);
    }

    /** Confirms the recorded proof when the transaction response was lost. */
    public boolean hasPublished(Fence owner) throws SQLException {
        return ownership.inTransaction(connection -> {
            OwnershipStore.lockEpoch(connection, OwnershipStore.id(owner.stream()));
            var closure = find(connection, owner.stream(), owner.epoch());
            return closure != null && owner.equals(closure.owner()) && verifies(closure);
        });
    }

    public boolean isClosed(UUID stream, long epoch) throws SQLException {
        return ownership.inTransaction(connection -> OwnershipStore.lockEpoch(connection, OwnershipStore.id(stream)) == epoch
                && hasVerifiedClosure(connection, stream, epoch));
    }

    public Optional<Fence> tryAcquireAfterClose(UUID stream, UUID session, long expectedEpoch, Duration ttl)
            throws SQLException {
        return ownership.tryAcquire(stream, session, expectedEpoch, ttl,
                connection -> hasVerifiedClosure(connection, stream, expectedEpoch));
    }

    /** Checks whether the currently recorded boot directly follows the boot that persisted closure. */
    public boolean isClosedOnFollowingBoot(UUID stream, long epoch, UUID followingBoot) throws SQLException {
        Objects.requireNonNull(followingBoot);
        return ownership.inTransaction(connection -> OwnershipStore.lockEpoch(connection, OwnershipStore.id(stream)) == epoch
                && hasVerifiedEarlierClosure(connection, stream, epoch, followingBoot));
    }

    /** Transfers ownership only if the direct following boot is still current at the locked decision. */
    public Optional<Fence> tryAcquireOnFollowingBoot(UUID stream, UUID session, long expectedEpoch,
                                                     Duration ttl, UUID followingBoot) throws SQLException {
        Objects.requireNonNull(followingBoot);
        return ownership.tryAcquire(stream, session, expectedEpoch, ttl,
                connection -> hasVerifiedEarlierClosure(connection, stream, expectedEpoch, followingBoot));
    }

    private boolean hasVerifiedEarlierClosure(Connection connection, UUID stream, long epoch, UUID followingBoot)
            throws SQLException {
        var closure = find(connection, stream, epoch);
        var current = boots.readVerified(connection, stream);
        if (proofKind != ProofKind.DIRECT || closure == null || current == null || !current.session().equals(followingBoot)
                || !current.predecessor().equals(successor) || current.generation() - 1 != closure.generation()
                || !OwnershipStore.hasRecordedOwner(connection, closure.owner())) {
            return false;
        }
        var recordedBoot = boots.readVerified(connection, stream, closure.generation());
        return matches(closure, recordedBoot, CommitStore.readHead(connection, stream), connection);
    }

    private boolean hasVerifiedClosure(Connection connection, UUID stream, long epoch) throws SQLException {
        var closure = find(connection, stream, epoch);
        return closure != null && OwnershipStore.hasRecordedOwner(connection, closure.owner())
                && matches(closure, boots.readVerified(connection, stream), CommitStore.readHead(connection, stream),
                connection);
    }

    private boolean matches(Closure closure, ProxyBootStore.Proof boot, CommittedHead head, Connection connection)
            throws SQLException {
        return boot != null && boot.generation() == closure.generation()
                && matchesBoot(connection, boot)
                && closure.head().equals(head) && verifies(closure)
                && (proofKind != ProofKind.UNRELEASED || matchesReleaseHistory(connection, closure.owner(), head));
    }

    private boolean matchesReleaseHistory(Connection connection, Fence owner, CommittedHead head) throws SQLException {
        return proofKind == ProofKind.UNRELEASED
                ? !RouteReleaseStore.hasRecordedPermit(connection, head)
                : predecessorPermits.hasSignedHead(connection, owner, head);
    }

    private boolean matchesBoot(Connection connection, ProxyBootStore.Proof boot) throws SQLException {
        if (boot == null || !boot.session().equals(successor)) {
            return false;
        }
        if (proofKind == ProofKind.DIRECT) {
            return boot.predecessor().equals(predecessor);
        }
        if (proofKind == ProofKind.UNRELEASED) {
            if (boot.generation() != 2 || !boot.predecessor().equals(predecessor)) {
                return false;
            }
            var serving = boots.readVerified(connection, boot.stream(), 1);
            return serving != null && serving.session().equals(predecessor);
        }
        if (boot.generation() != 3) {
            return false;
        }
        var serving = boots.readVerified(connection, boot.stream(), 1);
        var interrupted = boots.readVerified(connection, boot.stream(), 2);
        return serving != null && serving.session().equals(predecessor)
                && interrupted != null && interrupted.predecessor().equals(serving.session())
                && boot.predecessor().equals(interrupted.session());
    }

    static boolean hasStoredClosure(Connection connection, Fence owner) throws SQLException {
        return find(connection, owner.stream(), owner.epoch()) != null;
    }

    private static Closure find(Connection connection, UUID stream, long epoch) throws SQLException {
        try (var query = OwnershipStore.statement(connection, FIND)) {
            bindOwner(query, stream, epoch);
            try (var row = query.executeQuery()) {
                if (!row.next()) {
                    return null;
                }
                var owner = new Fence(stream, readId(row.getBytes(1)), epoch);
                var head = new CommittedHead(stream, readId(row.getBytes(5)), epoch, row.getLong(6), row.getBytes(7));
                return new Closure(owner, readId(row.getBytes(2)), readId(row.getBytes(3)), row.getLong(4),
                        head, row.getBytes(8));
            }
        }
    }

    private static void insert(Connection connection, Closure closure) throws SQLException {
        try (var insert = OwnershipStore.statement(connection, INSERT)) {
            bindOwner(insert, closure.owner().stream(), closure.owner().epoch());
            insert.setBytes(3, OwnershipStore.id(closure.owner().session()));
            insert.setBytes(4, OwnershipStore.id(closure.predecessor()));
            insert.setBytes(5, OwnershipStore.id(closure.successor()));
            insert.setLong(6, closure.generation());
            insert.setBytes(7, OwnershipStore.id(closure.head().operation()));
            insert.setLong(8, closure.head().tick());
            insert.setBytes(9, closure.head().digest());
            insert.setBytes(10, closure.signature());
            insert.executeUpdate();
        }
    }

    private static void bindOwner(PreparedStatement request, UUID stream, long epoch) throws SQLException {
        request.setBytes(1, OwnershipStore.id(stream));
        request.setLong(2, epoch);
    }

    private byte[] message(Fence owner, UUID predecessor, UUID successor, long generation, CommittedHead head) {
        var domain = proofKind.domain;
        return ByteBuffer.allocate(domain.length + 5 * 16 + 3 * Long.BYTES + DurabilityReceipt.DIGEST_BYTES)
                .put(domain).put(OwnershipStore.id(owner.stream())).putLong(owner.epoch())
                .put(OwnershipStore.id(owner.session())).put(OwnershipStore.id(predecessor))
                .put(OwnershipStore.id(successor)).putLong(generation).put(OwnershipStore.id(head.operation()))
                .putLong(head.tick()).put(head.digest()).array();
    }

    private static byte[] sign(byte[] message, PrivateKey key) throws SQLException {
        try {
            var signer = Signature.getInstance("Ed25519");
            signer.initSign(key);
            signer.update(message);
            return signer.sign();
        } catch (GeneralSecurityException error) {
            throw new SQLException("Could not sign successor closure", error);
        }
    }

    private boolean verifies(Closure closure) throws SQLException {
        if (!closure.predecessor().equals(predecessor) || !closure.successor().equals(successor)) {
            return false;
        }
        try {
            var verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(proxyKey);
            verifier.update(message(closure.owner(), predecessor, successor, closure.generation(), closure.head()));
            return verifier.verify(closure.signature());
        } catch (GeneralSecurityException error) {
            throw new SQLException("Could not verify successor closure", error);
        }
    }

    private static UUID readId(byte[] bytes) {
        var value = ByteBuffer.wrap(bytes);
        return new UUID(value.getLong(), value.getLong());
    }
}
