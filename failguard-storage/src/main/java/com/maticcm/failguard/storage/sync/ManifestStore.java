package com.maticcm.failguard.storage.sync;

import java.io.IOException;

/** Storage for immutable deployment manifests addressed by their BLAKE3 IDs. */
public interface ManifestStore {
    void save(DeploymentManifest manifest) throws IOException;

    DeploymentManifest load(String id) throws IOException;
}
