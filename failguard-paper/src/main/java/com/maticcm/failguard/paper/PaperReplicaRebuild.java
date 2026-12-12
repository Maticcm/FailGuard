package com.maticcm.failguard.paper;

import com.maticcm.failguard.storage.DetachedJournalSeed;
import com.maticcm.failguard.storage.TickJournal;
import com.maticcm.failguard.storage.content.RecoveryMembers;
import com.maticcm.failguard.storage.content.RecoveryMembers.Descriptor;
import com.maticcm.failguard.storage.space.RecoveryHeadroom;
import com.maticcm.failguard.storage.sync.DetachedReplica;
import com.maticcm.failguard.storage.sync.ReplicaReadiness;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/** Reconstructs the configured returning Paper node from authenticated, immutable alpha inputs. */
public final class PaperReplicaRebuild implements AutoCloseable {
    public record JournalStorage(Path seeds, RecoveryHeadroom seedBudget,
                                 Path receiverCopies, RecoveryHeadroom receiverBudget) {
        public JournalStorage {
            Objects.requireNonNull(seeds);
            Objects.requireNonNull(seedBudget);
            Objects.requireNonNull(receiverCopies);
            Objects.requireNonNull(receiverBudget);
        }
    }

    private final ReplicaReadiness.Held held;
    private final DetachedJournalSeed seed;
    private final JournalStorage storage;
    private boolean handedOff;

    private PaperReplicaRebuild(ReplicaReadiness.Held held, DetachedJournalSeed seed, JournalStorage storage) {
        this.held = held;
        this.seed = seed;
        this.storage = storage;
    }

    /** Run on the returning node's I/O worker with gameplay and prepare admission closed. */
    public static PaperReplicaRebuild prepareDownloaded(ReplicaReadiness readiness, ReplicaReadiness.Authority authority,
                                                        DetachedReplica.DeploymentInput preinstalledDeployment,
                                                        PaperReplicaLineageTransfer.Download download,
                                                        JournalStorage storage) throws IOException {
        var attempt = download.attempt();
        return prepare(readiness, attempt, authority, preinstalledDeployment, attempt.selection().expected(), download,
                storage);
    }

    /** Run on the returning node's I/O worker with gameplay and prepare admission closed. */
    public static PaperReplicaRebuild prepare(ReplicaReadiness readiness, ReplicaReadiness.Attempt attempt,
                                              ReplicaReadiness.Authority authority,
                                              DetachedReplica.DeploymentInput preinstalledDeployment,
                                              List<Descriptor> offered, RecoveryMembers.Source authenticatedSource,
                                              JournalStorage storage) throws IOException {
        var held = readiness.prepare(attempt, authority, preinstalledDeployment, offered, authenticatedSource);
        try {
            var seed = DetachedJournalSeed.prepare(storage.seeds(), TickJournal.DEFAULT_LIMIT, storage.seedBudget(),
                    held, authority);
            return new PaperReplicaRebuild(held, seed, storage);
        } catch (IOException | RuntimeException | Error failure) {
            try {
                held.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    public synchronized ReplicaReadiness.Evidence evidence(ReplicaReadiness.Authority authority) throws IOException {
        return held.evidence(authority);
    }

    /**
     * The runtime owns the returned writer. Keep this rebuild held through independent authority
     * approval, epoch adoption and receiver startup. No transport is enabled by this call.
     */
    public synchronized DetachedJournalSeed.ReceiverCopy takeReceiver(ReplicaReadiness.Authority authority)
            throws IOException {
        if (handedOff) {
            throw new IOException("Replacement journal was already handed off for this rebuild");
        }
        var receiver = seed.openReceiverCopy(storage.receiverCopies(), storage.receiverBudget(), authority);
        handedOff = true;
        return receiver;
    }

    @Override
    public synchronized void close() throws IOException {
        try (held; seed) {
            // Release the seed before the readiness pins.
        }
    }
}
