package com.maticcm.failguard.storage.sync;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ManifestMerkleIndexTest {
    @Test
    void matchesFullComparisonForRevisionsRenamesTombstonesAndDirectoryMoves() {
        var beforeFiles = new TreeMap<ArtifactPath, DeploymentManifest.Artifact>();
        for (String path : List.of("plugins/old/tool/data.bin", "plugins/old/tool/b.bin",
                "plugins/same.jar", "plugins/refresh.jar", "plugins/a-", "plugins/a/b")) {
            beforeFiles.put(new ArtifactPath(path), artifact("a"));
        }
        var afterFiles = new TreeMap<>(beforeFiles);
        afterFiles.put(new ArtifactPath("plugins/new/tool/b.bin"), afterFiles.remove(new ArtifactPath("plugins/old/tool/b.bin")));
        afterFiles.put(new ArtifactPath("plugins/new/tool/data.bin"), afterFiles.remove(new ArtifactPath("plugins/old/tool/data.bin")));
        afterFiles.put(new ArtifactPath("plugins/a-"), artifact("b"));
        afterFiles.put(new ArtifactPath("plugins/a/b"), artifact("b"));
        afterFiles.put(new ArtifactPath("plugins/refresh.jar"), artifact("c"));
        var before = create(beforeFiles, null);
        var after = create(afterFiles, before);
        var baseIndex = ManifestMerkleIndex.build(before);
        var rebuilt = ManifestMerkleIndex.build(after);
        List<ArtifactPath> expected = fullDiff(before, after);
        assertEquals(7, expected.size());
        assertEquals(expected, baseIndex.differences(rebuilt));
        assertEquals(expected, rebuilt.differences(baseIndex));
        var changes = new TreeMap<ArtifactPath, DeploymentManifest.Entry>();
        expected.forEach(path -> changes.put(path, after.entries().get(path)));
        var incremental = baseIndex.update(changes);
        assertEquals(rebuilt.rootDigest(), incremental.rootDigest());
        assertTrue(rebuilt.differences(incremental).isEmpty());
        assertEquals(expected, baseIndex.differences(incremental));
        assertEquals(baseIndex.rootDigest(), baseIndex.update(Map.of()).rootDigest());
    }

    @Test
    void distinguishesAmbiguousNamesAndTreatsDuplicatesAsSeparatePaths() {
        var a = create(Map.of(new ArtifactPath("a/bc"), artifact("1"),
                new ArtifactPath("a/b"), artifact("1")), null);
        var b = create(Map.of(new ArtifactPath("ab/c"), artifact("1"),
                new ArtifactPath("a-b"), artifact("1")), null);
        var left = ManifestMerkleIndex.build(a);
        var right = ManifestMerkleIndex.build(b);
        assertNotEquals(left.rootDigest(), right.rootDigest());
        assertEquals(fullDiff(a, b), left.differences(right));
        assertEquals(4, left.differences(right).size());
    }

    static List<ArtifactPath> fullDiff(DeploymentManifest from, DeploymentManifest to) {
        var keys = new TreeSet<>(from.entries().keySet());
        keys.addAll(to.entries().keySet());
        var changed = new ArrayList<ArtifactPath>();
        for (ArtifactPath key : keys) {
            if (!java.util.Objects.equals(from.entries().get(key), to.entries().get(key))) {
                changed.add(key);
            }
        }
        return changed;
    }

    static DeploymentManifest create(Map<ArtifactPath, DeploymentManifest.Artifact> membership,
                                     DeploymentManifest previous) {
        return DeploymentManifest.create(new UUID(0, 1), new UUID(0, 2), 123, membership, previous);
    }

    static DeploymentManifest.Artifact artifact(String digit) {
        return new DeploymentManifest.Artifact(InventoryPolicy.Category.PLUGIN_DATA, digit.repeat(64), 100);
    }
}
