package com.maticcm.failguard.storage.sync;

import com.maticcm.failguard.storage.content.RecoveryMembers;
import com.maticcm.failguard.storage.content.RecoveryMembers.Descriptor;
import com.maticcm.failguard.storage.content.RecoveryMembers.JournalKey;
import com.maticcm.failguard.storage.content.RecoveryMembers.Selection;
import com.maticcm.failguard.storage.fs.LocalCustody;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Local evidence for an authority-controlled rebuild attempt. It cannot grant serving permission. */
public final class ReplicaReadiness implements AutoCloseable {
    public record Instance(UUID replica, UUID custody) {
        public Instance {
            Objects.requireNonNull(replica);
            Objects.requireNonNull(custody);
        }
    }

    public record Attempt(UUID id, UUID activeOwner, long activeEpoch, Selection selection, Instance replica) {
        public Attempt {
            Objects.requireNonNull(id);
            Objects.requireNonNull(activeOwner);
            Objects.requireNonNull(selection);
            Objects.requireNonNull(replica);
            if (activeEpoch < selection.generation().head().epoch() || activeOwner.equals(replica.replica())) {
                throw new IllegalArgumentException("Invalid independent replica rebuild authority");
            }
        }
    }

    @FunctionalInterface
    public interface Authority {
        /** Read the current fenced selection and attempt from the authenticated authority. */
        Attempt currentAttempt() throws IOException;
    }

    /** A local custody observation, valid for handoff only while the matching handle remains live. */
    public record Evidence(Attempt attempt, String recoverySelectionId, String memberSetId,
                           DeploymentStaging.Durability deploymentDurability,
                           RecoveryMembers.Durability journalDurability) {
    }

    public final class Held implements AutoCloseable {
        private final Attempt attempt;
        private final DetachedReplica.Prepared prepared;
        private boolean invalid;
        private boolean closed;

        private Held(Attempt attempt, DetachedReplica.Prepared prepared) {
            this.attempt = attempt;
            this.prepared = prepared;
        }

        /** Reverify held deployment and journal bytes and obtain a fresh observation for handoff. */
        public Evidence evidence(Authority authority) throws IOException {
            try {
                requireHeld();
                requireCurrent(attempt, authority);
                prepared.reverifyPublication();
                requireCurrent(attempt, authority);
                synchronized (this) {
                    requireHeld();
                    var observed = prepared.journalReceipt();
                    return new Evidence(attempt, observed.selectionId(), observed.memberSetId(),
                            DeploymentStaging.Durability.FORCED_FILES_WITH_ATOMIC_PUBLICATION_RECORD,
                            observed.durability());
                }
            } catch (IOException | RuntimeException | Error failure) {
                invalidate();
                throw failure;
            }
        }

        /** Read exact immutable seed bytes while the selected attempt still holds custody. */
        public InputStream openJournalMember(Authority authority, JournalKey key) throws IOException {
            InputStream child = null;
            try {
                requireHeld();
                requireCurrent(attempt, authority);
                child = prepared.openJournalMember(key);
                requireCurrent(attempt, authority);
                requireHeld();
                return child;
            } catch (IOException | RuntimeException | Error failure) {
                invalidate();
                if (child != null) {
                    try {
                        child.close();
                    } catch (IOException closeFailure) {
                        failure.addSuppressed(closeFailure);
                    }
                }
                throw failure;
            }
        }

        private synchronized void invalidate() {
            invalid = true;
        }

        private synchronized void requireHeld() throws IOException {
            if (invalid || closed || !custody.isValid()) {
                throw new IOException("Replica readiness custody is no longer live");
            }
        }

        @Override
        public synchronized void close() throws IOException {
            if (!closed) {
                invalid = true;
                prepared.close();
                closed = true;
                release();
            }
        }
    }

    private final DetachedReplica replica;
    private final LocalCustody custody;
    private final Instance instance;
    private boolean occupied;

    private ReplicaReadiness(DetachedReplica replica, LocalCustody custody, Instance instance) {
        this.replica = replica;
        this.custody = custody;
        this.instance = instance;
    }

    /** The caller supplies the identity authenticated for this replica; the custody ID is fresh per open. */
    public static ReplicaReadiness open(Path privateRoot, UUID authenticatedReplica, DetachedReplica worker)
            throws IOException {
        Objects.requireNonNull(worker);
        var instance = new Instance(authenticatedReplica, UUID.randomUUID());
        var custody = LocalCustody.acquire(privateRoot.resolve("replica-readiness.lock"));
        return new ReplicaReadiness(worker, custody, instance);
    }

    public Instance instance() {
        return instance;
    }

    /** Requalify local publication for this attempt; plain integrity-only reopen is insufficient. */
    public Held prepare(Attempt attempt, Authority authority, DetachedReplica.DeploymentInput deployment,
                        List<Descriptor> offered, RecoveryMembers.Source source) throws IOException {
        claim(attempt);
        DetachedReplica.Prepared prepared = null;
        try {
            requireCurrent(attempt, authority);
            prepared = replica.prepare(attempt.selection(), deployment, offered, source);
            var observed = prepared.journalReceipt();
            if (!observed.selection().equals(attempt.selection())
                    || !prepared.checkedDeployment().manifestId().equals(attempt.selection().generation().deploymentManifestId())
                    || observed.durability() != RecoveryMembers.Durability.CATALOG_FILES_FORCED_AND_ATOMICALLY_PUBLISHED) {
                throw new IOException("Detached replica lacks exact publication evidence");
            }
            prepared.establishDeploymentPublication();
            var held = new Held(attempt, prepared);
            held.evidence(authority);
            return held;
        } catch (IOException | RuntimeException | Error failure) {
            if (prepared != null) {
                try {
                    prepared.close();
                } catch (IOException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            release();
            throw failure;
        }
    }

    private synchronized void claim(Attempt attempt) throws IOException {
        if (!custody.isValid() || occupied || !instance.equals(attempt.replica())) {
            throw new IOException("Replica rebuild attempt has no available current local custody");
        }
        occupied = true;
    }

    private synchronized void release() {
        occupied = false;
    }

    private static void requireCurrent(Attempt attempt, Authority authority) throws IOException {
        if (!attempt.equals(authority.currentAttempt())) {
            throw new IOException("Replica rebuild attempt is no longer current");
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (occupied) {
            throw new IOException("Replica readiness still holds a preparation or handoff");
        }
        custody.close();
    }
}
