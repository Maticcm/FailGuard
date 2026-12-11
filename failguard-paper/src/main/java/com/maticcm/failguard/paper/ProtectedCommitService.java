package com.maticcm.failguard.paper;

import com.maticcm.failguard.database.CommitStore;
import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.storage.DurabilityReceipt;
import com.maticcm.failguard.storage.PrepareProtocol;
import com.maticcm.failguard.storage.TickMutation;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.sql.SQLException;
import java.util.Objects;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.sql.DataSource;
import org.bukkit.Bukkit;

/** Performs a bounded, authenticated prepare followed by a fenced SQL commit on an I/O worker. */
public final class ProtectedCommitService {
    private static final int CONNECT_TIMEOUT_MILLIS = 3000;

    private final CommitStore commits;
    private final SSLContext peerTls;
    private final InetSocketAddress standby;
    private final PublicKey standbyProofKey;

    ProtectedCommitService(DataSource database, SSLContext peerTls, InetSocketAddress standby, PublicKey standbyProofKey) {
        this.standbyProofKey = Objects.requireNonNull(standbyProofKey);
        this.commits = new CommitStore(Objects.requireNonNull(database), this.standbyProofKey);
        this.peerTls = Objects.requireNonNull(peerTls);
        this.standby = Objects.requireNonNull(standby);
    }

    /** Phase timestamps from System.nanoTime, returned only after the authoritative decision is verified. */
    public record DecisionTiming(long receiptVerifiedNanos, long committedNanos) {
    }

    public DecisionTiming commit(Fence fence, TickMutation mutation)
            throws IOException, GeneralSecurityException, SQLException {
        if (Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("Protected commit cannot run on the simulation thread");
        }
        if (!fence.stream().equals(mutation.stream()) || fence.epoch() != mutation.epoch()) {
            throw new IllegalArgumentException("Mutation does not match the owner fence");
        }
        DurabilityReceipt receipt;
        try (var socket = (SSLSocket) peerTls.getSocketFactory().createSocket()) {
            socket.connect(standby, CONNECT_TIMEOUT_MILLIS);
            var parameters = socket.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(parameters);
            receipt = PrepareProtocol.send(socket, mutation, standbyProofKey);
        }
        long receiptVerified = System.nanoTime();
        try {
            commits.commit(fence, mutation, receipt);
        } catch (SQLException failure) {
            CommitStore.Outcome outcome;
            try {
                outcome = commits.decide(mutation);
            } catch (SQLException reconciliationFailure) {
                failure.addSuppressed(reconciliationFailure);
                throw failure;
            }
            if (outcome != CommitStore.Outcome.COMMITTED) {
                throw failure;
            }
        }
        return new DecisionTiming(receiptVerified, System.nanoTime());
    }
}
