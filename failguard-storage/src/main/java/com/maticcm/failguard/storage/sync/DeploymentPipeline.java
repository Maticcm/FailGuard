package com.maticcm.failguard.storage.sync;

import com.maticcm.failguard.storage.MutationCodec;
import com.maticcm.failguard.storage.content.ContentCatalog;
import com.maticcm.failguard.storage.reconcile.DirtyReconciliation;
import com.maticcm.failguard.storage.space.RecoveryHeadroom;
import com.maticcm.failguard.storage.transfer.ChunkTransfer;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.bouncycastle.crypto.digests.Blake3Digest;

/** Worker-side synchronization of operator-approved detached deployment snapshots. */
public final class DeploymentPipeline {
    private static final int CHUNK_BYTES = 64 * 1024;
    private static final long MAX_ARTIFACT_BYTES = 1024L * 1024 * 1024;

    private record RequiredCapacity(RecoveryHeadroom stage, RecoveryHeadroom transfer) {
    }

    private static final class DownloadBudget {
        private long remaining;

        private DownloadBudget(long bytes) {
            if (bytes < 0) {
                throw new IllegalArgumentException("Invalid deployment download budget");
            }
            remaining = bytes;
        }

        private void receive(int bytes) throws IOException {
            if (bytes > remaining) {
                throw new IOException("Deployment exceeds the remaining download budget");
            }
            remaining -= bytes;
        }
    }

    private final InventoryPolicy policy;
    private final FileInventory inventory;
    private final ManifestStore manifests;
    private final DeploymentStaging staging;
    private final Path stagingRoot;
    private final Path transferRoot;
    private final long artifactLimit;
    private final int objectLimit;

    public DeploymentPipeline(InventoryPolicy policy, ManifestStore manifests,
                              Path stagingRoot, Path transferRoot, int maxObjects, int maxDepth,
                              long artifactLimit, long deploymentLimit) throws IOException {
        if (artifactLimit < 0 || artifactLimit > MAX_ARTIFACT_BYTES) {
            throw new IllegalArgumentException("Invalid pipeline artifact limit");
        }
        this.policy = policy;
        this.inventory = new FileInventory(policy, maxObjects, maxDepth);
        this.manifests = Objects.requireNonNull(manifests);
        this.stagingRoot = stagingRoot.toAbsolutePath().normalize();
        this.transferRoot = StableFileHash.requireRoot(transferRoot);
        requireDisjoint(this.stagingRoot, this.transferRoot);
        this.staging = new DeploymentStaging(this.stagingRoot, policy, deploymentLimit, maxObjects);
        this.artifactLimit = artifactLimit;
        this.objectLimit = maxObjects;
    }

    /** Consume one dirty claim. An omitted previous member needs explicit retirement and verified absence. */
    public Optional<DeploymentManifest> reconcile(DirtyReconciliation queue, Path privateSnapshot,
                                                    UUID node, UUID deployment, long createdMillis,
                                                    String previousId, Map<ArtifactPath, String> approvals,
                                                    Set<ArtifactPath> retirements) throws IOException {
        if (approvals.size() > objectLimit || retirements.size() > objectLimit) {
            throw new IllegalArgumentException("Deployment requests exceed the inventory object limit");
        }
        var claim = queue.claim();
        if (claim.isEmpty()) {
            return Optional.empty();
        }
        DeploymentManifest selected;
        try {
            FileInventory.checkInterrupted();
            var previous = previousId == null ? null : manifests.load(previousId);
            if (previous != null && (!node.equals(previous.source()) || !deployment.equals(previous.deployment()))) {
                throw new IOException("Previous manifest belongs to a different source or deployment");
            }
            selected = discover(privateSnapshot, node, deployment, createdMillis, previous,
                    Map.copyOf(approvals), Set.copyOf(retirements));
            FileInventory.checkInterrupted();
            manifests.save(selected);
        } catch (IOException | RuntimeException failure) {
            try {
                queue.complete(claim.orElseThrow(), false);
            } catch (IOException requeue) {
                failure.addSuppressed(requeue);
            }
            throw failure;
        }
        queue.complete(claim.orElseThrow(), true);
        return Optional.of(selected);
    }

    private DeploymentManifest discover(Path source, UUID node, UUID deployment, long createdMillis,
                                        DeploymentManifest previous, Map<ArtifactPath, String> approvals,
                                        Set<ArtifactPath> retirements) throws IOException {
        Path root = StableFileHash.requireRoot(source);
        checkSourceRoot(root);
        var discovered = new HashMap<ArtifactPath, FileInventory.Entry>();
        for (var entry : inventory.scan(root)) {
            discovered.put(entry.path(), entry);
        }
        for (var path : retirements) {
            var old = previous == null ? null : previous.entries().get(path);
            if (old == null || old.deleted() || approvals.containsKey(path)
                    || !StableFileHash.lacksRegularFile(root, path)) {
                throw new IOException("Invalid deployment retirement or source path still present");
            }
        }
        boolean changed = previous == null;
        if (previous != null) {
            for (var entry : previous.entries().entrySet()) {
                if (!entry.getValue().deleted() && !approvals.containsKey(entry.getKey())
                        && !retirements.contains(entry.getKey())) {
                    throw new IOException("Previously managed artifact has no approval or explicit retirement");
                }
            }
            changed = !retirements.isEmpty();
        }
        var members = new HashMap<ArtifactPath, DeploymentManifest.Artifact>();
        for (var approval : approvals.entrySet()) {
            var path = approval.getKey();
            var entry = discovered.get(path);
            if (entry == null || entry.decision().disposition() != InventoryPolicy.Disposition.OFFLINE_STAGING) {
                throw new IOException("Approved source artifact is missing or ineligible");
            }
            var artifact = DeploymentManifest.Artifact.verify(policy, root, path, approval.getValue(), artifactLimit);
            members.put(path, artifact);
            var prior = previous == null ? null : previous.entries().get(path);
            changed |= prior == null || !artifact.equals(prior.artifact());
        }
        return changed ? DeploymentManifest.create(node, deployment, createdMillis, members, previous) : previous;
    }

    /**
     * Execute a verified lineage into private staging. The source must be a stable detached snapshot.
     * The selected and installed IDs are supplied by the deployment controller.
     */
    public DeploymentStaging.Staged stage(String selectedId, String installedId, List<String> extensionIds,
                                          Path privateSnapshot, long downloadBudget) throws IOException {
        return stage(selectedId, installedId, extensionIds, privateSnapshot, downloadBudget, () -> {});
    }

    /** Reuse already-retained local bytes. The caller holds its read pin until staging returns. */
    public DeploymentStaging.Staged stageWithRetainedContent(String selectedId, String installedId,
            List<String> extensionIds, Path privateSnapshot, long downloadBudget, ContentCatalog.ReadPin retained)
            throws IOException {
        return stage(selectedId, installedId, extensionIds, privateSnapshot, downloadBudget, () -> {},
                Objects.requireNonNull(retained));
    }

    DeploymentStaging.Staged stage(String selectedId, String installedId, List<String> extensionIds,
                                    Path privateSnapshot, long downloadBudget, Runnable afterChunk) throws IOException {
        return stage(selectedId, installedId, extensionIds, privateSnapshot, downloadBudget, afterChunk, null);
    }

    private DeploymentStaging.Staged stage(String selectedId, String installedId, List<String> extensionIds,
             Path privateSnapshot, long downloadBudget, Runnable afterChunk, ContentCatalog.ReadPin retained)
            throws IOException {
        return stage(selectedId, installedId, extensionIds, privateSnapshot, downloadBudget, afterChunk, retained, null);
    }

    DeploymentStaging.Staged stageRequired(String selectedId, String installedId, List<String> extensionIds,
            Path privateSnapshot, long downloadBudget, RecoveryHeadroom stageBudget, RecoveryHeadroom transferBudget)
            throws IOException {
        boolean sharedFilesystem = Files.getFileStore(stagingRoot).equals(Files.getFileStore(transferRoot));
        if (sharedFilesystem != (stageBudget == transferBudget)) {
            throw new IOException("Replica deployment budgets do not match the staging and transfer filesystems");
        }
        return stage(selectedId, installedId, extensionIds, privateSnapshot, downloadBudget, () -> {}, null,
                new RequiredCapacity(stageBudget, transferBudget));
    }

    private DeploymentStaging.Staged stage(String selectedId, String installedId, List<String> extensionIds,
            Path privateSnapshot, long downloadBudget, Runnable afterChunk, ContentCatalog.ReadPin retained,
            RequiredCapacity capacity) throws IOException {
        var downloads = new DownloadBudget(downloadBudget);
        Path root = StableFileHash.requireRoot(privateSnapshot);
        checkSourceRoot(root);
        if (extensionIds.size() > 64) {
            throw new IllegalArgumentException("Deployment lineage exceeds pipeline limit");
        }
        var installed = installedId == null ? null : manifests.load(installedId);
        var selected = manifests.load(selectedId);
        var extension = new ArrayList<DeploymentManifest>();
        for (String id : extensionIds) {
            extension.add(manifests.load(id));
        }
        var observations = new HashMap<ArtifactPath, DeploymentTransferPlan.Inspection>();
        Path installedRoot = installed == null ? null : stagingRoot.resolve(installed.id());
        if (installed != null) {
            for (var entry : installed.entries().entrySet()) {
                if (entry.getValue().deleted()) {
                    continue;
                }
                try {
                    var verified = StableFileHash.observe(installedRoot, entry.getKey(), artifactLimit);
                    observations.put(entry.getKey(), new DeploymentTransferPlan.Inspection(
                            DeploymentTransferPlan.LocalState.VERIFIED, verified.digest(), verified.size()));
                } catch (InterruptedIOException cancelled) {
                    throw cancelled;
                } catch (IOException failure) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw failure;
                    }
                    observations.put(entry.getKey(), new DeploymentTransferPlan.Inspection(
                            DeploymentTransferPlan.LocalState.CORRUPT, null, 0));
                }
            }
        }
        var retainedMembers = retained == null ? Map.<String, ContentCatalog.Blob>of() : retained.members();
        // A restart can reuse verified disk chunks, which the dry-run planner cannot yet observe.
        var plan = DeploymentTransferPlan.build(selectedId, installed, extension, observations,
                retainedMembers, Long.MAX_VALUE);
        if (capacity == null) {
            return publish(selected, plan, installedRoot, root, downloads, afterChunk, retained);
        }
        if (Files.exists(stagingRoot.resolve(selected.id()), LinkOption.NOFOLLOW_LINKS)) {
            return staging.verify(selected);
        }

        long stageBytes = 0;
        long transferBytes;
        try {
            for (var operation : plan.preparation()) {
                stageBytes = Math.addExact(stageBytes, operation.expected().artifact().size());
            }
            // Assembly can allocate the whole artifact even when the receive allowance is zero.
            transferBytes = Math.addExact(plan.estimatedBytes(), Math.min(downloadBudget, plan.estimatedBytes()));
            if (capacity.stage() == capacity.transfer()) {
                stageBytes = Math.addExact(stageBytes, transferBytes);
            }
        } catch (ArithmeticException oversized) {
            throw new IOException("Replica deployment write budget exceeds supported bounds", oversized);
        }
        try (var stageReservation = reserveRequired(capacity.stage(), stageBytes);
             var transferReservation = capacity.stage() == capacity.transfer() ? null
                     : reserveRequired(capacity.transfer(), transferBytes)) {
            return publish(selected, plan, installedRoot, root, downloads, afterChunk, retained);
        }
    }

    private static RecoveryHeadroom.Reservation reserveRequired(RecoveryHeadroom budget, long bytes) throws IOException {
        return budget.reserve(RecoveryHeadroom.Work.REQUIRED, Math.max(1, bytes))
                .orElseThrow(() -> new IOException("Insufficient required deployment capacity"));
    }

    private DeploymentStaging.Staged publish(DeploymentManifest selected, DeploymentTransferPlan plan,
            Path installedRoot, Path root, DownloadBudget downloads, Runnable afterChunk,
            ContentCatalog.ReadPin retained) throws IOException {
        var operations = new HashMap<ArtifactPath, DeploymentTransferPlan.Operation>();
        for (var op : plan.preparation()) {
            operations.put(op.path(), op);
        }
        var readable = new HashMap<ArtifactPath, Path>();
        var result = staging.stage(selected, (path, artifact) -> {
            var op = operations.get(path);
            Path received = switch (op.action()) {
                case ALREADY_VERIFIED, VERIFY_EXISTING -> StableFileHash.resolve(installedRoot, path);
                case REUSE_INSTALLED, COPY_RENAME_SOURCE -> StableFileHash.resolve(installedRoot, op.source());
                case REUSE_STAGED -> readable.get(op.source());
                case REUSE_RETAINED -> null;
                case DOWNLOAD_NEW, DOWNLOAD_MODIFIED, DOWNLOAD_REPAIR -> receive(root, path, artifact, downloads, afterChunk);
                case DEFERRED -> throw new IOException("Deployment still has deferred content");
            };
            if (op.action() == DeploymentTransferPlan.Action.REUSE_RETAINED) {
                return retained.open(artifact.digest());
            }
            if (received == null) {
                throw new IOException("Deployment reuse source is unavailable");
            }
            readable.put(path, received);
            return Files.newInputStream(received, LinkOption.NOFOLLOW_LINKS);
        });
        var checked = staging.verify(selected);
        if (!checked.members().equals(result.members())) {
            throw new IOException("Published deployment differs after staging");
        }
        return result;
    }

    public DeploymentStaging.Staged verify(String manifestId) throws IOException {
        return staging.verify(manifests.load(manifestId));
    }

    DeploymentStaging.ReplicaPin pinReplica(String manifestId) throws IOException {
        return staging.pinReplica(manifests.load(manifestId));
    }

    private Path receive(Path root, ArtifactPath path, DeploymentManifest.Artifact artifact,
                         DownloadBudget downloads, Runnable afterChunk) throws IOException {
        if (artifact.size() > artifactLimit) {
            throw new IOException("Artifact exceeds pipeline limit");
        }
        Path file = StableFileHash.resolve(root, path);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.equals(file.toRealPath())) {
            throw new IOException("Artifact source is not a regular snapshot file");
        }
        try (var source = Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            var digests = new ArrayList<String>();
            var whole = new Blake3Digest();
            long remaining = artifact.size();
            while (remaining > 0) {
                byte[] bytes = readChunk(source, (int) Math.min(CHUNK_BYTES, remaining));
                digests.add(HexFormat.of().formatHex(MutationCodec.blake3(bytes)));
                whole.update(bytes, 0, bytes.length);
                remaining -= bytes.length;
            }
            byte[] digest = new byte[32];
            whole.doFinal(digest, 0);
            if (source.size() != artifact.size() || !HexFormat.of().formatHex(digest).equals(artifact.digest())) {
                throw new IOException("Transfer source differs from the approved artifact");
            }
            var plan = new ChunkTransfer.Plan(artifact.size(), CHUNK_BYTES, artifact.digest(), digests);
            try (var receiver = ChunkTransfer.open(transferRoot, plan, artifactLimit)) {
                var ready = Set.copyOf(receiver.verifiedChunks());
                for (int index = 0; index < digests.size(); index++) {
                    if (!ready.contains(index)) {
                        long offset = (long) index * CHUNK_BYTES;
                        int length = (int) Math.min(CHUNK_BYTES, artifact.size() - offset);
                        downloads.receive(length);
                        source.position(offset);
                        receiver.accept(index, readChunk(source, length));
                        afterChunk.run();
                    }
                }
                return receiver.stageArtifact();
            }
        }
    }

    private static byte[] readChunk(SeekableByteChannel source, int bytes) throws IOException {
        var buffer = ByteBuffer.allocate(bytes);
        while (buffer.hasRemaining()) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("Deployment transfer interrupted");
            }
            if (source.read(buffer) <= 0) {
                throw new EOFException("Incomplete snapshot artifact");
            }
        }
        return buffer.array();
    }

    private void checkSourceRoot(Path path) {
        requireDisjoint(path, stagingRoot);
        requireDisjoint(path, transferRoot);
    }

    private static void requireDisjoint(Path a, Path b) {
        if (a.startsWith(b) || b.startsWith(a)) {
            throw new IllegalArgumentException("Deployment roots must be disjoint");
        }
    }
}
