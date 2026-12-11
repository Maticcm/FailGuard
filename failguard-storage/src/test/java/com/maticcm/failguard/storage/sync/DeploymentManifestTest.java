package com.maticcm.failguard.storage.sync;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DeploymentManifestTest {
    private static final UUID SOURCE = new UUID(0, 9);
    private static final UUID DEPLOYMENT = new UUID(0, 10);
    private static final ArtifactPath PAPER = new ArtifactPath("paper.jar");
    @TempDir Path temp;

    @BeforeEach
    void usePhysicalFixtureDirectory() throws IOException {
        temp = temp.toRealPath();
    }

    @Test
    void allowsLiveFilesToReplaceDirectoriesWithOnlyRetiredDescendants() throws IOException {
        var path = new ArtifactPath("plugins/Example/data");
        var child = new ArtifactPath("plugins/Example/data/old.bin");
        var artifact = new DeploymentManifest.Artifact(InventoryPolicy.Category.PLUGIN_DATA, "1".repeat(64), 100);
        var source = new UUID(0, 4);
        var deployment = new UUID(0, 5);
        var original = DeploymentManifest.create(source, deployment, 1, Map.of(child, artifact), null);
        var replacement = DeploymentManifest.create(source, deployment, 2, Map.of(path, artifact), original);
        var decoded = DeploymentManifest.decode(replacement.encode());
        decoded.requireSuccessorOf(original);
        assertEquals(artifact, decoded.entries().get(path).artifact());
        assertTrue(decoded.entries().get(child).deleted());
        assertThrows(IllegalArgumentException.class, () -> DeploymentManifest.create(source, deployment,
                2, Map.of(path, artifact, child, artifact), original));
        var restored = DeploymentManifest.create(source, deployment, 3, Map.of(child, artifact), decoded);
        restored.requireSuccessorOf(decoded);
        assertTrue(restored.entries().get(path).deleted());
        assertEquals(artifact, restored.entries().get(child).artifact());
    }

    @Test
    void roundTripsCanonicalBytesRegardlessOfInputOrder() throws IOException {
        var a = new ArtifactPath("plugins/A.jar");
        var b = new ArtifactPath("plugins/B.jar");
        var first = new LinkedHashMap<ArtifactPath, DeploymentManifest.Artifact>();
        first.put(a, artifact("0"));
        first.put(b, artifact("1"));
        var second = new LinkedHashMap<ArtifactPath, DeploymentManifest.Artifact>();
        second.put(b, artifact("1"));
        second.put(a, artifact("0"));
        var original = create(first, null);
        var reordered = create(second, null);
        assertEquals(original.id(), reordered.id());
        assertArrayEquals(original.encode(), reordered.encode());
        var decoded = DeploymentManifest.decode(original.encode());
        assertEquals(SOURCE, decoded.source());
        assertEquals(DEPLOYMENT, decoded.deployment());
        assertEquals(123, decoded.createdEpochMillis());
        assertEquals(1, decoded.generation());
        assertNull(decoded.parent());
        assertEquals(List.of(a, b), List.copyOf(decoded.entries().keySet()));
        assertEquals(original.entries(), decoded.entries());
        assertArrayEquals(original.encode(), decoded.encode());
        assertThrows(UnsupportedOperationException.class, () -> decoded.entries().clear());
    }

    @Test
    void retainsTombstonesAndRejectsAnUnrelatedOrStaleHead() throws IOException {
        var oldPath = new ArtifactPath("plugins/old.jar");
        var newPath = new ArtifactPath("plugins/new.jar");
        var original = create(Map.of(PAPER, artifact("0"), oldPath, artifact("1")), null);
        var moved = create(Map.of(PAPER, artifact("0"), newPath, artifact("1")), original);
        var next = create(Map.of(PAPER, artifact("2"), newPath, artifact("1")), moved);
        assertEquals(original.id(), moved.parent());
        assertEquals(1, moved.entries().get(PAPER).revision());
        assertEquals(new DeploymentManifest.Entry(2, null), moved.entries().get(oldPath));
        assertEquals(2, moved.entries().get(newPath).revision());
        assertEquals(new DeploymentManifest.Entry(2, null), next.entries().get(oldPath));
        assertEquals(3, next.entries().get(PAPER).revision());
        DeploymentManifest.decode(next.encode()).requireSuccessorOf(moved);
        assertThrows(IllegalArgumentException.class, () -> next.requireSuccessorOf(original));
        assertThrows(IllegalArgumentException.class, () -> moved.requireSuccessorOf(next));

        byte[] falsified = moved.encode();
        // Revision of the first lexicographic path follows the header, path length and path.
        int revisionOffset = 60 + 32 + 2 + PAPER.value().length();
        ByteBuffer.wrap(falsified).putLong(revisionOffset, 2);
        var inconsistent = DeploymentManifest.decode(falsified);
        assertThrows(IllegalArgumentException.class, () -> inconsistent.requireSuccessorOf(original));
    }

    @Test
    void rejectsNoncanonicalAndCollidingPaths() throws IOException {
        byte[] valid = ManifestCrashWriter.manifest().encode();
        for (int length = 0; length < valid.length; length++) {
            byte[] truncated = Arrays.copyOf(valid, length);
            assertThrows(IOException.class, () -> DeploymentManifest.decode(truncated), "cut at " + length);
        }
        byte[] unknownVersion = valid.clone();
        ByteBuffer.wrap(unknownVersion).putInt(4, 2);
        assertThrows(IOException.class, () -> DeploymentManifest.decode(unknownVersion));
        byte[] invalidCount = valid.clone();
        ByteBuffer.wrap(invalidCount).putInt(56, Integer.MAX_VALUE);
        assertThrows(IOException.class, () -> DeploymentManifest.decode(invalidCount));
        assertThrows(IOException.class, () -> DeploymentManifest.decode(Arrays.copyOf(valid, valid.length + 1)));
        for (var paths : List.of(List.of("plugins/Tool.jar", "plugins/tool.jar"),
                List.of("Plugins/Test/a", "plugins/Test/b"), List.of("plugins/test", "plugins/test/a"))) {
            assertThrows(IllegalArgumentException.class, () -> create(Map.of(
                    new ArtifactPath(paths.getFirst()), artifact("0"),
                    new ArtifactPath(paths.getLast()), artifact("1")), null));
        }
    }

    @Test
    void checksOfflinePolicyAndExactBytesBeforeCatalogingAnArtifact() throws IOException {
        var secret = new ArtifactPath("forwarding.secret");
        var worldPack = new ArtifactPath("world/datapacks/p.zip");
        var policy = new InventoryPolicy(Set.of(new ArtifactPath("world")),
                Set.of(PAPER, secret, worldPack), Set.of());
        for (ArtifactPath path : List.of(PAPER, secret, worldPack)) {
            Path file = temp.resolve(path.value());
            Files.createDirectories(file.getParent());
            Files.writeString(file, "abc");
        }
        var approved = "6437b3ac38465133ffb63b75273a8db548c558465d79db03fd359c6cd5bd9d85";
        var verified = DeploymentManifest.Artifact.verify(policy, temp, PAPER, approved, 3);
        assertEquals(approved, verified.digest());
        assertEquals(3, verified.size());
        for (ArtifactPath path : List.of(secret, worldPack)) {
            assertThrows(IOException.class, () -> DeploymentManifest.Artifact.verify(policy, temp, path, approved, 3));
        }
        Files.writeString(temp.resolve(PAPER.value()), "xyz");
        assertThrows(IOException.class, () -> DeploymentManifest.Artifact.verify(policy, temp, PAPER, approved, 3));
    }

    @Test
    void persistsConcurrentlyAndRejectsCorruptBytes() throws Exception {
        var store = new LocalManifestStore(temp);
        var manifest = ManifestCrashWriter.manifest();
        var barrier = new CyclicBarrier(2);
        Runnable awaitBothPublications = () -> {
            try {
                barrier.await(10, TimeUnit.SECONDS);
            } catch (Exception failure) {
                throw new AssertionError("Expected two forced pending manifests", failure);
            }
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { store.save(manifest, awaitBothPublications); return manifest.id(); });
            var second = pool.submit(() -> { store.save(manifest, awaitBothPublications); return manifest.id(); });
            assertEquals(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
        }
        assertArrayEquals(manifest.encode(), new LocalManifestStore(temp).load(manifest.id()).encode());
        Path published = temp.resolve(manifest.id() + ".fgdm");
        byte[] tampered = Files.readAllBytes(published);
        tampered[tampered.length - 1] ^= 1;
        Files.write(published, tampered);
        assertThrows(IOException.class, () -> store.load(manifest.id()));
        assertThrows(IOException.class, () -> store.save(manifest));
        assertThrows(IllegalArgumentException.class, () -> store.load("../server.properties"));
    }

    @Test
    void acceptsDeniedMoveOnlyWhenAnIndependentPublisherSavedTheExpectedManifest() throws IOException {
        var manifest = ManifestCrashWriter.manifest();
        var winner = new LocalManifestStore(temp);
        var competing = new LocalManifestStore(temp, (pending, destination) -> {
            winner.save(manifest);
            throw new AccessDeniedException(pending.toString(), destination.toString(), null);
        });
        competing.save(manifest);
        assertArrayEquals(manifest.encode(), winner.load(manifest.id()).encode());
    }

    @Test
    void preservesDeniedMoveWhenPublicationIsMissingOrCorrupt() throws IOException {
        var manifest = ManifestCrashWriter.manifest();
        for (boolean corrupt : List.of(false, true)) {
            Path root = Files.createDirectory(temp.resolve(Boolean.toString(corrupt)));
            var denied = new AccessDeniedException("fixture");
            var store = new LocalManifestStore(root, (pending, destination) -> {
                if (corrupt) {
                    Files.writeString(destination, "invalid manifest");
                }
                throw denied;
            });
            assertSame(denied, assertThrows(AccessDeniedException.class, () -> store.save(manifest)));
            assertEquals(1, denied.getSuppressed().length);
            try (var paths = Files.list(root)) {
                assertEquals(corrupt ? 1 : 0, paths.count());
            }
        }
    }

    @Test
    void processDeathBeforeAndAfterAtomicPublication() throws Exception {
        var manifest = ManifestCrashWriter.manifest();
        for (String phase : List.of("before-publish", "after-publish")) {
            Path directory = Files.createDirectory(temp.resolve(phase));
            String classpath = String.join(java.io.File.pathSeparator,
                    location(ManifestCrashWriter.class), location(DeploymentManifest.class),
                    location(org.bouncycastle.crypto.digests.Blake3Digest.class));
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", classpath, ManifestCrashWriter.class.getName(), directory.toString(), phase)
                    .redirectErrorStream(true).start();
            try {
                assertTimeoutPreemptively(Duration.ofSeconds(15), () ->
                        assertEquals("BARRIER", process.inputReader().readLine()));
            } finally {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            }
            var reopened = new LocalManifestStore(directory);
            if (phase.equals("before-publish")) {
                assertThrows(NoSuchFileException.class, () -> reopened.load(manifest.id()));
                try (var files = Files.list(directory)) {
                    assertEquals(1, files.filter(path -> path.getFileName().toString().endsWith(".part")).count());
                }
                reopened.save(manifest);
            }
            assertArrayEquals(manifest.encode(), reopened.load(manifest.id()).encode());
        }
    }

    private static String location(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private static DeploymentManifest create(Map<ArtifactPath, DeploymentManifest.Artifact> membership,
                                             DeploymentManifest previous) {
        return DeploymentManifest.create(SOURCE, DEPLOYMENT, 123, membership, previous);
    }

    private static DeploymentManifest.Artifact artifact(String hex) {
        return new DeploymentManifest.Artifact(InventoryPolicy.Category.PLUGIN_JAR, hex.repeat(64), 100);
    }
}
