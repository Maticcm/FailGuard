package com.maticcm.failguard.storage.sync;

import com.maticcm.failguard.storage.content.ContentCatalog;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Calculates a dry-run plan for a caller-selected deployment head. */
public record DeploymentTransferPlan(String selectedHead, List<Operation> preparation,
                                     List<Retirement> retirements, long estimatedBytes) {
    private static final int MAX_LINEAGE = 64;

    public enum Action {
        ALREADY_VERIFIED, VERIFY_EXISTING, DOWNLOAD_NEW, DOWNLOAD_MODIFIED, DOWNLOAD_REPAIR,
        REUSE_INSTALLED, REUSE_STAGED, REUSE_RETAINED, COPY_RENAME_SOURCE, DEFERRED
    }

    public enum LocalState {
        VERIFIED, MISSING, CORRUPT
    }

    public record Inspection(LocalState state, String digest, long bytes) {
        public Inspection {
            Objects.requireNonNull(state);
            if (state == LocalState.VERIFIED) {
                DeploymentManifest.validateDigest(digest);
                if (bytes < 0) {
                    throw new IllegalArgumentException("Invalid verified artifact length");
                }
            } else if (digest != null || bytes != 0) {
                throw new IllegalArgumentException("An unavailable artifact carries no verified content");
            }
        }

        boolean matches(DeploymentManifest.Artifact artifact) {
            return state == LocalState.VERIFIED && digest.equals(artifact.digest()) && bytes == artifact.size();
        }
    }

    /** Source paths identify verified installed bytes or an earlier preparation dependency. */
    public record Operation(ArtifactPath path, Action action, DeploymentManifest.Entry expected,
                            ArtifactPath source, long estimatedBytes) {
    }

    /** Requires a stage-wide verification barrier and an exact old-content check at execution. */
    public record Retirement(ArtifactPath path, DeploymentManifest.Entry tombstone,
                             DeploymentManifest.Artifact installed) {
    }

    private record Content(String digest, long size) {
        Content(DeploymentManifest.Artifact artifact) {
            this(artifact.digest(), artifact.size());
        }
    }

    public DeploymentTransferPlan {
        preparation = List.copyOf(preparation);
        retirements = List.copyOf(retirements);
    }

    /** A zero-byte operation can still require local verification before staging is complete. */
    public boolean hasDeferredContent() {
        return preparation.stream().anyMatch(operation -> operation.action() == Action.DEFERRED);
    }

    /**
     * The selected head comes from the deployment authority. The extension includes each manifest
     * after the supplied installed head and must end at that exact selection.
     */
    public static DeploymentTransferPlan build(String selectedHead, DeploymentManifest installed,
                                               List<DeploymentManifest> extension,
                                               Map<ArtifactPath, Inspection> observations, long downloadBudget) {
        return build(selectedHead, installed, extension, observations, Map.of(), downloadBudget);
    }

    static DeploymentTransferPlan build(String selectedHead, DeploymentManifest installed,
                                        List<DeploymentManifest> extension, Map<ArtifactPath, Inspection> observations,
                                        Map<String, ContentCatalog.Blob> retained, long downloadBudget) {
        if (downloadBudget < 0 || observations.size() > DeploymentManifest.MAX_ENTRIES) {
            throw new IllegalArgumentException("Invalid deployment planning limits");
        }
        var target = verifyExtension(selectedHead, installed, extension);
        Map<ArtifactPath, DeploymentManifest.Entry> old = installed == null ? Map.of() : installed.entries();
        var reusable = new HashMap<Content, ArtifactPath>();
        old.forEach((path, entry) -> {
            Inspection observed = observations.get(path);
            if (!entry.deleted() && observed != null && observed.matches(entry.artifact())) {
                reusable.putIfAbsent(new Content(entry.artifact()), path);
            }
        });
        target.entries().forEach((path, entry) -> {
            Inspection observed = observations.get(path);
            if (!entry.deleted() && observed != null && observed.matches(entry.artifact())) {
                reusable.putIfAbsent(new Content(entry.artifact()), path);
            }
        });
        var prepared = new HashMap<Content, ArtifactPath>();
        var preparation = new ArrayList<Operation>();
        var retirements = new ArrayList<Retirement>();
        long remaining = downloadBudget;
        for (var item : target.entries().entrySet()) {
            ArtifactPath path = item.getKey();
            DeploymentManifest.Entry entry = item.getValue();
            DeploymentManifest.Entry existing = old.get(path);
            boolean installedLive = existing != null && !existing.deleted();
            if (entry.deleted()) {
                if (installedLive) {
                    retirements.add(new Retirement(path, entry, existing.artifact()));
                }
                continue;
            }

            var artifact = entry.artifact();
            var content = new Content(artifact);
            Inspection observed = observations.get(path);
            ArtifactPath source = null;
            long bytes = 0;
            Action action;
            if (observed != null && observed.matches(artifact)) {
                action = Action.ALREADY_VERIFIED;
            } else if ((source = reusable.get(content)) != null) {
                DeploymentManifest.Entry sourceTarget = target.entries().get(source);
                action = !source.equals(path) && sourceTarget != null && sourceTarget.deleted() && !installedLive
                        ? Action.COPY_RENAME_SOURCE : Action.REUSE_INSTALLED;
            } else if (retained.containsKey(artifact.digest())
                    && retained.get(artifact.digest()).bytes() == artifact.size()) {
                action = Action.REUSE_RETAINED;
            } else if ((source = prepared.get(content)) != null) {
                action = Action.REUSE_STAGED;
            } else if (observed == null && installedLive && artifact.equals(existing.artifact())) {
                action = Action.VERIFY_EXISTING;
            } else if (artifact.size() > remaining) {
                action = Action.DEFERRED;
            } else {
                action = installedLive && artifact.equals(existing.artifact()) ? Action.DOWNLOAD_REPAIR
                        : installedLive ? Action.DOWNLOAD_MODIFIED : Action.DOWNLOAD_NEW;
                bytes = artifact.size();
                remaining -= bytes;
            }
            if (action != Action.DEFERRED && action != Action.VERIFY_EXISTING) {
                prepared.putIfAbsent(content, path);
            }
            preparation.add(new Operation(path, action, entry, source, bytes));
        }
        return new DeploymentTransferPlan(target.id(), preparation, retirements, downloadBudget - remaining);
    }

    private static DeploymentManifest verifyExtension(String selectedHead, DeploymentManifest installed,
                                                     List<DeploymentManifest> extension) {
        DeploymentManifest.validateDigest(selectedHead);
        if (extension.size() > MAX_LINEAGE) {
            throw new IllegalArgumentException("Deployment lineage exceeds planner limit");
        }
        var current = installed;
        for (DeploymentManifest next : extension) {
            if (current == null) {
                if (next.generation() != 1) {
                    throw new IllegalArgumentException("Deployment bootstrap must include its first generation");
                }
            } else {
                next.requireSuccessorOf(current);
            }
            current = next;
        }
        if (current == null || !current.id().equals(selectedHead)) {
            throw new IllegalArgumentException("Deployment plan does not reach the selected head");
        }
        return current;
    }
}
