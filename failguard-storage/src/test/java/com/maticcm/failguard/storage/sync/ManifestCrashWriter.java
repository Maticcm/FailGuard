package com.maticcm.failguard.storage.sync;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

final class ManifestCrashWriter {
    static DeploymentManifest manifest() {
        return DeploymentManifest.create(new UUID(0, 9), new UUID(0, 10), 123,
                Map.of(new ArtifactPath("paper.jar"), new DeploymentManifest.Artifact(
                        InventoryPolicy.Category.SERVER_SOFTWARE, "0123456789abcdef".repeat(4), 123)), null);
    }

    public static void main(String[] args) throws Exception {
        var store = new LocalManifestStore(Path.of(args[0]));
        if (args[1].equals("before-publish")) {
            store.save(manifest(), ManifestCrashWriter::barrier);
        } else {
            store.save(manifest());
            barrier();
        }
    }

    private static void barrier() {
        System.out.println("BARRIER");
        System.out.flush();
        try {
            new CountDownLatch(1).await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
