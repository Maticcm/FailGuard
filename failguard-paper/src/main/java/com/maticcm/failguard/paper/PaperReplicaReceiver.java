package com.maticcm.failguard.paper;

import com.maticcm.failguard.database.CommitStore;
import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.storage.DurabilityReceipt;
import com.maticcm.failguard.storage.PrepareProtocol;
import com.maticcm.failguard.storage.StandbyPrepare;
import com.maticcm.failguard.storage.TickJournal;
import com.maticcm.failguard.storage.TickMutation;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetSocketAddress;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.sql.DataSource;

/** Installed Paper receiver for one admitted active fence and its exclusive replica journal. */
public final class PaperReplicaReceiver implements AutoCloseable {
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(8);

    @FunctionalInterface
    public interface Admission {
        /** Verify the authenticated peer and recheck the active fence and replica eligibility. */
        void verify(SSLSession peer, Fence active) throws GeneralSecurityException, SQLException, IOException;
    }

    @FunctionalInterface
    interface DecisionLookup {
        CommitStore.Outcome decide(TickMutation mutation) throws SQLException;
    }

    /** Used by the receiver's one I/O worker; all other journal writers remain excluded. */
    static final class JournalBridge {
        private final Fence active;
        private final TickJournal journal;
        private final StandbyPrepare prepare;
        private final DecisionLookup decisions;

        JournalBridge(Fence active, TickJournal journal, PrivateKey key, DecisionLookup decisions) {
            if (!active.stream().equals(journal.stream())) {
                throw new IllegalArgumentException("Replica journal belongs to another stream");
            }
            this.active = active;
            this.journal = journal;
            this.prepare = new StandbyPrepare(journal, key);
            this.decisions = decisions;
        }

        DurabilityReceipt prepare(TickMutation mutation) throws IOException, GeneralSecurityException, SQLException {
            if (!active.stream().equals(mutation.stream()) || active.epoch() != mutation.epoch()) {
                throw new IOException("Prepare does not belong to the admitted active fence");
            }
            var pending = journal.pending().orElse(null);
            if (pending != null && pending.operation().equals(mutation.operation())) {
                if (!pending.equals(mutation)) {
                    throw new IOException("Prepare retries must preserve the exact pending mutation");
                }
                return prepare.prepare(mutation);
            }
            if (journal.state(mutation.operation()) != null) {
                throw new IOException("A decided operation cannot be prepared again");
            }
            if (pending != null) {
                if (pending.epoch() != active.epoch() || mutation.parent() != pending.tick()
                        || decisions.decide(pending) != CommitStore.Outcome.COMMITTED) {
                    throw new IOException("The preceding prepare has no matching authoritative commit");
                }
                journal.recordDecision(active.epoch(), pending.operation(), TickJournal.State.COMMITTED);
            }
            return prepare.prepare(mutation);
        }
    }

    private final SSLServerSocket listener;
    private final Fence active;
    private final Admission admission;
    private final JournalBridge bridge;
    private final Logger log;
    private final Thread worker;
    private SSLSocket connection;
    private TickJournal journal;
    private boolean stopping;

    private PaperReplicaReceiver(SSLServerSocket listener, Fence active, Admission admission, JournalBridge bridge,
                                 TickJournal journal, Logger log) {
        this.listener = listener;
        this.active = active;
        this.admission = admission;
        this.bridge = bridge;
        this.journal = journal;
        this.log = log;
        worker = Thread.ofVirtual().name("failguard-replica-prepare").unstarted(this::receive);
    }

    /**
     * The caller has already checked the full lineage and adopted the active epoch on this same
     * journal handle. A successful start transfers handle ownership to this receiver.
     */
    public static PaperReplicaReceiver start(SSLContext tls, InetSocketAddress bind, DataSource database,
                                             Fence active, TickJournal journal, PrivateKey replicaSigningKey,
                                             PublicKey replicaProofKey, Admission admission, Logger log)
            throws IOException {
        Objects.requireNonNull(admission);
        Objects.requireNonNull(log);
        var commits = new CommitStore(database, replicaProofKey);
        var bridge = new JournalBridge(active, journal, replicaSigningKey, commits::decide);
        var listener = (SSLServerSocket) tls.getServerSocketFactory().createServerSocket();
        try {
            listener.setNeedClientAuth(true);
            listener.setEnabledProtocols(new String[]{"TLSv1.3"});
            listener.bind(bind, 1);
            var receiver = new PaperReplicaReceiver(listener, active, admission, bridge, journal, log);
            receiver.worker.start();
            return receiver;
        } catch (IOException | RuntimeException | Error failure) {
            try {
                listener.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    private void receive() {
        while (!listener.isClosed()) {
            SSLSocket socket;
            try {
                socket = (SSLSocket) listener.accept();
            } catch (IOException failure) {
                if (!listener.isClosed()) {
                    log.warning("FailGuard replica prepare listener stopped accepting connections.");
                }
                return;
            }
            try (socket) {
                synchronized (this) {
                    if (stopping) {
                        return;
                    }
                    connection = socket;
                }
                PrepareProtocol.serve(socket, mutation -> {
                    try {
                        admission.verify(socket.getSession(), active);
                        var receipt = bridge.prepare(mutation);
                        admission.verify(socket.getSession(), active);
                        return receipt;
                    } catch (SQLException failure) {
                        throw new IOException("Cannot verify replica prepare authority", failure);
                    }
                });
            } catch (IOException | GeneralSecurityException | RuntimeException failure) {
                log.log(Level.FINE, "FailGuard replica refused a prepare exchange.");
            } finally {
                synchronized (this) {
                    connection = null;
                }
            }
        }
    }

    /** On an I/O worker, stop prepare admission and transfer the still-exclusive journal for recovery. */
    public TickJournal stopAndTakeJournal() throws IOException {
        stop();
        synchronized (this) {
            if (journal == null) {
                throw new IOException("Replica receiver journal ownership was already released");
            }
            TickJournal owned = journal;
            journal = null;
            return owned;
        }
    }

    /** Close on an I/O worker. */
    @Override
    public void close() throws IOException {
        stop();
        synchronized (this) {
            if (journal != null) {
                journal.close();
                journal = null;
            }
        }
    }

    private void stop() throws IOException {
        synchronized (this) {
            stopping = true;
            try {
                listener.close();
            } finally {
                if (connection != null) {
                    connection.close();
                }
            }
        }
        // Interrupting an active append can close the journal's FileChannel before recovery takes it.
        try {
            if (!worker.join(STOP_TIMEOUT)) {
                throw new IOException("Replica prepare worker did not stop; journal remains held");
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while stopping replica prepare worker");
        }
    }
}
