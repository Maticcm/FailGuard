package com.maticcm.failguard.storage.sync;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalMerkleCacheTest {
    @TempDir Path temp;

    @Test
    void reloadsSameRootAndRepairsTruncatedCorruptAndWrongManifestCaches() throws IOException {
        var firstPath = new ArtifactPath("plugins/Example/a.bin");
        var secondPath = new ArtifactPath("plugins/Example/b.bin");
        var artifact = new DeploymentManifest.Artifact(InventoryPolicy.Category.PLUGIN_DATA, "1".repeat(64), 100);
        var node = new UUID(0, 1);
        var target = new UUID(0, 2);
        var first = DeploymentManifest.create(node, target, 1, Map.of(firstPath, artifact), null);
        var second = DeploymentManifest.create(node, target, 2, Map.of(secondPath, artifact), first);
        var cache = new LocalMerkleCache(temp);
        var expected = ManifestMerkleIndex.build(first);
        assertEquals(expected.rootDigest(), cache.open(first).rootDigest());
        assertTrue(new LocalMerkleCache(temp).open(first).differences(expected).isEmpty());

        Path file = temp.resolve(first.id() + ".fgmi");
        byte[] canonical = Files.readAllBytes(file);
        byte[] corrupt = canonical.clone();
        corrupt[corrupt.length - 1] ^= 0x42;
        for (byte[] invalid : new byte[][] {new byte[1], corrupt}) {
            Files.write(file, invalid);
            assertEquals(expected.rootDigest(), cache.open(first).rootDigest());
            assertArrayEquals(canonical, Files.readAllBytes(file));
        }
        cache.open(second);
        Files.write(file, Files.readAllBytes(temp.resolve(second.id() + ".fgmi")));
        assertEquals(expected.rootDigest(), cache.open(first).rootDigest());
        assertArrayEquals(canonical, Files.readAllBytes(file));
        var differences = cache.open(first).differences(cache.open(second));
        assertEquals(java.util.List.of(firstPath, secondPath), differences);
    }
}
