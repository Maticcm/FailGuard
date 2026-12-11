package com.maticcm.failguard.storage.sync;

import static com.maticcm.failguard.storage.sync.DeploymentTransferPlan.Action.*;
import static com.maticcm.failguard.storage.sync.DeploymentTransferPlan.LocalState.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class DeploymentTransferPlanTest {
    private static final UUID SOURCE = new UUID(0, 7);
    private static final UUID DEPLOYMENT = new UUID(0, 8);

    @Test
    void stagesRenameAndDuplicateCopiesBeforeGuardedRetirement() {
        var old = path("old.jar");
        var renamed = path("renamed.jar");
        var same = path("same.jar");
        var unchanged = path("unchanged.jar");
        var broken = path("broken.jar");
        var modified = path("modified.jar");
        var a = path("a.jar");
        var b = path("b.jar");
        var retired = path("retired.jar");

        var first = manifest(Map.of(old, artifact("0"), retired, artifact("1"), same, artifact("2"),
                unchanged, artifact("3"), broken, artifact("4"), modified, artifact("5")), null);
        var second = manifest(Map.of(renamed, artifact("0"), same, artifact("2"),
                unchanged, artifact("3"), broken, artifact("4"), modified, artifact("6"),
                a, artifact("7"), b, artifact("7")), first);
        var observations = Map.of(old, present("0"), same, present("2"),
                broken, new DeploymentTransferPlan.Inspection(CORRUPT, null, 0), modified, present("5"));
        var result = DeploymentTransferPlan.build(second.id(), first, List.of(second), observations, 300);
        var byPath = result.preparation().stream().collect(Collectors.toMap(
                DeploymentTransferPlan.Operation::path, operation -> operation));
        assertEquals(300, result.estimatedBytes());
        assertFalse(result.hasDeferredContent());
        assertEquals(DOWNLOAD_NEW, byPath.get(a).action());
        assertEquals(REUSE_STAGED, byPath.get(b).action());
        assertEquals(a, byPath.get(b).source());
        assertEquals(DOWNLOAD_REPAIR, byPath.get(broken).action());
        assertEquals(DOWNLOAD_MODIFIED, byPath.get(modified).action());
        assertEquals(COPY_RENAME_SOURCE, byPath.get(renamed).action());
        assertEquals(old, byPath.get(renamed).source());
        assertEquals(ALREADY_VERIFIED, byPath.get(same).action());
        assertEquals(VERIFY_EXISTING, byPath.get(unchanged).action());
        assertEquals(List.of(old, retired), result.retirements().stream().map(DeploymentTransferPlan.Retirement::path).toList());
        assertEquals(artifact("0"), result.retirements().getFirst().installed());
        assertEquals(second.entries().get(old), result.retirements().getFirst().tombstone());
    }

    @Test
    void neverInventsLocalReuseOrStagesADeferredDependency() {
        var a = path("a.jar");
        var b = path("b.jar");
        var outside = path("unmanaged.jar");
        var initial = manifest(Map.of(a, artifact("0"), b, artifact("0")), null);
        var plan = DeploymentTransferPlan.build(initial.id(), null, List.of(initial), Map.of(outside, present("0")), 99);
        assertTrue(plan.hasDeferredContent());
        assertEquals(List.of(DEFERRED, DEFERRED),
                plan.preparation().stream().map(DeploymentTransferPlan.Operation::action).toList());
        assertEquals(0, plan.estimatedBytes());
        assertTrue(plan.retirements().isEmpty());

        plan = DeploymentTransferPlan.build(initial.id(), null, List.of(initial), Map.of(b, present("0")), 0);
        assertFalse(plan.hasDeferredContent());
        assertEquals(List.of(REUSE_INSTALLED, ALREADY_VERIFIED),
                plan.preparation().stream().map(DeploymentTransferPlan.Operation::action).toList());
        assertEquals(b, plan.preparation().getFirst().source());
    }

    @Test
    void requiresTheCompleteSelectedLineageAndPlansDeterministically() {
        var a = path("a.jar");
        var b = path("b.jar");
        var first = manifest(Map.of(a, artifact("0")), null);
        var second = manifest(Map.of(), first);
        var latest = manifest(Map.of(a, artifact("1"), b, artifact("2")), second);
        assertThrows(IllegalArgumentException.class,
                () -> DeploymentTransferPlan.build(latest.id(), first, List.of(latest), Map.of(), 500));
        assertThrows(IllegalArgumentException.class,
                () -> DeploymentTransferPlan.build(second.id(), latest, List.of(second), Map.of(), 500));
        assertThrows(IllegalArgumentException.class,
                () -> DeploymentTransferPlan.build(latest.id(), null, List.of(second, latest), Map.of(), 500));
        assertThrows(IllegalArgumentException.class,
                () -> DeploymentTransferPlan.build(second.id(), first, List.of(second, latest), Map.of(), 500));

        var observations = new LinkedHashMap<ArtifactPath, DeploymentTransferPlan.Inspection>();
        observations.put(b, present("2"));
        observations.put(a, present("0"));
        var expected = DeploymentTransferPlan.build(latest.id(), first, List.of(second, latest), observations, 100);
        assertEquals(expected, DeploymentTransferPlan.build(latest.id(), first, List.of(second, latest),
                observations.reversed(), 100));
        assertEquals(100, expected.estimatedBytes());
        assertEquals(List.of(DOWNLOAD_MODIFIED, ALREADY_VERIFIED),
                expected.preparation().stream().map(DeploymentTransferPlan.Operation::action).toList());
    }

    private static DeploymentManifest manifest(Map<ArtifactPath, DeploymentManifest.Artifact> membership,
                                               DeploymentManifest previous) {
        return DeploymentManifest.create(SOURCE, DEPLOYMENT, 123, membership, previous);
    }

    private static ArtifactPath path(String name) {
        return new ArtifactPath("plugins/" + name);
    }

    private static DeploymentManifest.Artifact artifact(String digit) {
        return new DeploymentManifest.Artifact(InventoryPolicy.Category.PLUGIN_JAR, digit.repeat(64), 100);
    }

    private static DeploymentTransferPlan.Inspection present(String digit) {
        return new DeploymentTransferPlan.Inspection(VERIFIED, digit.repeat(64), 100);
    }
}
