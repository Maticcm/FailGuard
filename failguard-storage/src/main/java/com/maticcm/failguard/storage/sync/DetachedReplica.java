package com.maticcm.failguard.storage.sync;

import com.maticcm.failguard.storage.content.ContentCatalog;
import com.maticcm.failguard.storage.content.RecoveryMembers;
import com.maticcm.failguard.storage.content.RecoveryMembers.Descriptor;
import com.maticcm.failguard.storage.content.RecoveryMembers.JournalKey;
import com.maticcm.failguard.storage.content.RecoveryMembers.Selection;
import com.maticcm.failguard.storage.space.RecoveryHeadroom;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/** Rebuilds the detached deployment and journal for one authority-selected replica generation. */
public final class DetachedReplica {
    public record DeploymentInput(String previousManifestId, List<String> extension, Path immutableSource,
                                  long downloadBudget) {
        public DeploymentInput {
            if (extension.size() > 64 || downloadBudget < 0) {
                throw new IllegalArgumentException("Invalid replica deployment transfer bounds");
            }
            extension = List.copyOf(extension);
            Objects.requireNonNull(immutableSource);
        }
    }

    /** Local evidence holds both the journal and the private deployment custody open. */
    public static final class Prepared implements AutoCloseable {
        private final DeploymentStaging.Staged checkedDeployment;
        private final DeploymentStaging.Durability deploymentDurability;
        private final RecoveryMembers.Verified journal;
        private final DeploymentStaging.ReplicaPin deployment;

        private Prepared(DeploymentStaging.Staged checkedDeployment, DeploymentStaging.Durability deploymentDurability,
                         RecoveryMembers.Verified journal, DeploymentStaging.ReplicaPin deployment) {
            this.checkedDeployment = checkedDeployment;
            this.deploymentDurability = deploymentDurability;
            this.journal = journal;
            this.deployment = deployment;
        }

        public DeploymentStaging.Staged checkedDeployment() {
            return checkedDeployment;
        }

        public DeploymentStaging.Durability deploymentDurability() {
            return deploymentDurability;
        }

        public RecoveryMembers.Receipt journalReceipt() {
            return journal.receipt();
        }

        public synchronized InputStream openJournalMember(JournalKey key) throws IOException {
            return journal.open(key);
        }

        synchronized void establishDeploymentPublication() throws IOException {
            deployment.establishPublication();
        }

        synchronized void reverifyPublication() throws IOException {
            journal.reverify();
            deployment.verifyPublication();
        }

        @Override
        public synchronized void close() throws IOException {
            journal.close();
            deployment.close();
        }
    }

    private final DeploymentPipeline deployment;
    private final ContentCatalog catalog;
    private final RecoveryHeadroom catalogBudget;
    private final RecoveryHeadroom stageBudget;
    private final RecoveryHeadroom transferBudget;

    /** The caller keeps roots detached and supplies one shared admission budget per filesystem. */
    public DetachedReplica(DeploymentPipeline deployment, ContentCatalog catalog, RecoveryHeadroom catalogBudget,
                           RecoveryHeadroom stageBudget, RecoveryHeadroom transferBudget) {
        this.deployment = Objects.requireNonNull(deployment);
        this.catalog = Objects.requireNonNull(catalog);
        this.catalogBudget = Objects.requireNonNull(catalogBudget);
        this.stageBudget = Objects.requireNonNull(stageBudget);
        this.transferBudget = Objects.requireNonNull(transferBudget);
    }

    public Prepared prepare(Selection selection, DeploymentInput input, List<Descriptor> offered,
                            RecoveryMembers.Source source) throws IOException {
        String manifestId = selection.generation().deploymentManifestId();
        var staged = deployment.stageRequired(manifestId, input.previousManifestId(), input.extension(),
                input.immutableSource(), input.downloadBudget(), stageBudget, transferBudget);
        var journal = RecoveryMembers.prepare(catalog, catalogBudget, selection, offered, source);
        return finish(journal, staged.durability());
    }

    /** Takes a fresh selection from the caller and checks both local parts without claiming new publication. */
    public Prepared reopen(Selection selection) throws IOException {
        return finish(RecoveryMembers.reopen(catalog, selection), DeploymentStaging.Durability.VERIFIED_ONLY);
    }

    private Prepared finish(RecoveryMembers.Verified journal, DeploymentStaging.Durability durability)
            throws IOException {
        try {
            String manifestId = journal.receipt().selection().generation().deploymentManifestId();
            var pin = deployment.pinReplica(manifestId);
            try {
                return new Prepared(pin.verify(), durability, journal, pin);
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    pin.close();
                } catch (IOException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
                throw failure;
            }
        } catch (IOException | RuntimeException | Error failure) {
            try {
                journal.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }
}
