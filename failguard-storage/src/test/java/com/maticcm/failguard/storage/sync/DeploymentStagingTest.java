package com.maticcm.failguard.storage.sync;

import static org.junit.jupiter.api.Assertions.*;

import com.maticcm.failguard.storage.MutationCodec;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

class DeploymentStagingTest {
    private static final ArtifactPath FILE = new ArtifactPath("plugins/test.jar");
    @TempDir Path temp;

    @Test
    void stagesAndReverifiesExactlyTheEligibleManifestMembers() throws IOException {
        var staging = stager(temp);
        var original = manifest();
        var staged = staging.stage(original, (path, artifact) -> new ByteArrayInputStream(new byte[] {1, 2, 3}));
        assertEquals(1, staged.files());
        assertEquals(3, staged.bytes());
        assertEquals(original.id(), staged.manifestId());
        Path file = staged.directory().resolve(FILE.value());
        assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(file));
        assertEquals(DeploymentStaging.Durability.FILES_FORCED_AND_ATOMICALLY_PUBLISHED, staged.durability());
        assertEquals(Map.of(FILE, original.entries().get(FILE).artifact()), staged.members());
        assertThrows(UnsupportedOperationException.class, () -> staged.members().clear());
        var checked = staging.verify(original);
        assertEquals(staged.members(), checked.members());
        assertEquals(DeploymentStaging.Durability.VERIFIED_ONLY, checked.durability());
        assertEquals(checked, staging.stage(original, (path, entry) -> {
            throw new AssertionError("Expected reuse of an already verified deployment");
        }));
        Files.createDirectory(staged.directory().resolve("unexpected"));
        assertThrows(IOException.class, () -> staging.verify(original));
        Files.delete(staged.directory().resolve("unexpected"));
        Files.write(file, new byte[] {9, 8, 7});
        assertThrows(IOException.class, () -> staging.verify(original));

        var next = DeploymentManifest.create(original.source(), original.deployment(), 456, Map.of(), original);
        var stagedNext = staging.stage(next, (path, artifact) -> {
            throw new AssertionError("Tombstones carry no content");
        });
        assertEquals(0, stagedNext.files());
        assertTrue(Files.exists(file));
    }

    @Test
    void policyAndResourceChecksRunBeforeOpeningSources() throws IOException {
        var original = manifest();
        var denied = new DeploymentStaging(temp, new InventoryPolicy(Set.of(), Set.of(FILE), Set.of(FILE)), 3, 10);
        var tooSmall = new DeploymentStaging(temp, policy(), 2, 10);
        var tooFew = new DeploymentStaging(temp, policy(), 3, 1);
        for (var staging : List.of(denied, tooSmall, tooFew)) {
            assertThrows(IOException.class, () -> staging.stage(original, (path, entry) -> {
                throw new AssertionError("Opened an ineligible deployment source");
            }));
        }
        try (var objects = Files.list(temp)) {
            assertEquals(0, objects.filter(path -> !path.getFileName().toString().equals("deployment-staging.lock")).count());
        }
    }

    @Test
    void mismatchedTruncatedAndTrailingContentNeverPublishes() throws IOException {
        var staging = stager(temp);
        var manifest = manifest();
        for (byte[] bytes : List.of(new byte[] {9, 8, 7}, new byte[] {1, 2}, new byte[] {1, 2, 3, 4})) {
            assertThrows(IOException.class, () -> staging.stage(manifest,
                    (path, entry) -> new ByteArrayInputStream(bytes)));
            assertFalse(Files.exists(temp.resolve(manifest.id())));
            try (var objects = Files.list(temp)) {
                assertEquals(0, objects.filter(path -> !path.getFileName().toString().equals("deployment-staging.lock")).count());
            }
        }
    }

    @Test
    void abruptProcessDeathLeavesOnlyVerifiedPublishedTreesVisible() throws Exception {
        var manifest = manifest();
        for (String phase : List.of("before", "after")) {
            Path root = Files.createDirectory(temp.resolve(phase));
            String classpath = String.join(java.io.File.pathSeparator,
                    location(CrashFixture.class), location(DeploymentStaging.class),
                    location(org.bouncycastle.crypto.digests.Blake3Digest.class));
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", classpath, CrashFixture.class.getName(), root.toString(), phase)
                    .redirectErrorStream(true).start();
            try {
                assertTimeoutPreemptively(Duration.ofSeconds(15), () ->
                        assertEquals("BARRIER", process.inputReader().readLine()));
                if (phase.equals("before")) {
                    assertThrows(IOException.class, () -> stager(root).cleanAbandoned(20));
                }
            } finally {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            }
            var stager = stager(root);
            if (phase.equals("before")) {
                assertThrows(IOException.class, () -> stager.verify(manifest));
                assertThrows(IOException.class, () -> stager.cleanAbandoned(1));
                assertEquals(1, stager.cleanAbandoned(20));
                stager.stage(manifest, (path, entry) -> new ByteArrayInputStream(new byte[] {1, 2, 3}));
            }
            assertEquals(0, stager.cleanAbandoned(20));
            Path file = stager.verify(manifest).directory().resolve(FILE.value());
            assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(file));
        }
    }

    @Test
    void unexpectedCandidateStopsCleanupAndLeavesOtherEntriesIntact() throws IOException {
        var staging = stager(temp);
        Path orphan = Files.createDirectory(temp.resolve(".deployment-00000000-0000-0000-0000-000000000001"));
        Path member = Files.writeString(orphan.resolve("member.jar"), "incomplete");
        Path invalid = Files.createFile(temp.resolve(".deployment-00000000-0000-0000-0000-000000000002"));
        Path unrelated = Files.createDirectory(temp.resolve(".deployment-manual"));
        assertThrows(IOException.class, () -> staging.cleanAbandoned(20));
        assertEquals("incomplete", Files.readString(member));
        Files.delete(invalid);
        assertEquals(1, staging.cleanAbandoned(20));
        assertFalse(Files.exists(orphan));
        assertTrue(Files.isDirectory(unrelated));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "FAILGUARD_TEST_STAGING_TMPFS", matches = ".+")
    void realDiskExhaustionLeavesThePublishedGenerationRecoverable() throws IOException {
        final long capacity = 2L * 1024 * 1024;
        Path filesystem = Path.of(System.getenv("FAILGUARD_TEST_STAGING_TMPFS")).toRealPath();
        var space = Files.getFileStore(filesystem);
        assertEquals("tmpfs", space.type());
        assertEquals(capacity, space.getTotalSpace());
        try (var members = Files.list(filesystem)) {
            assertEquals(0, members.count());
        }
        Path stagingRoot = Files.createDirectory(filesystem.resolve("staging"));
        var staging = stager(stagingRoot);
        var predecessor = manifest();
        var ready = staging.stage(predecessor, (path, entry) -> new ByteArrayInputStream(new byte[] {1, 2, 3}));
        byte[] replacement = {2, 4};
        String digest = HexFormat.of().formatHex(MutationCodec.blake3(replacement));
        var artifact = new DeploymentManifest.Artifact(InventoryPolicy.Category.PLUGIN_JAR, digest, replacement.length);
        var target = DeploymentManifest.create(predecessor.source(), predecessor.deployment(), 456,
                Map.of(FILE, artifact), predecessor);
        Path pressure = Files.createFile(filesystem.resolve("test-pressure"));
        try {
            assertThrows(IOException.class, () -> {
                try (var output = Files.newOutputStream(pressure)) {
                    var block = new byte[64 * 1024];
                    for (int i = 0; i < capacity / block.length; i++) {
                        output.write(block);
                    }
                }
            });
            assertEquals(0, Files.getFileStore(filesystem).getUsableSpace());
            assertThrows(IOException.class,
                    () -> staging.stage(target, (path, entry) -> new ByteArrayInputStream(replacement)));
            assertFalse(Files.exists(stagingRoot.resolve(target.id())));
            assertEquals(ready.members(), staging.verify(predecessor).members());
        } finally {
            Files.delete(pressure);
        }
        var retried = staging.stage(target, (path, entry) -> new ByteArrayInputStream(replacement));
        assertArrayEquals(replacement, Files.readAllBytes(retried.directory().resolve(FILE.value())));
        assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(ready.directory().resolve(FILE.value())));
    }

    private static DeploymentStaging stager(Path root) throws IOException {
        return new DeploymentStaging(root, policy(), 30, 10);
    }

    private static InventoryPolicy policy() {
        return new InventoryPolicy(Set.of(), Set.of(FILE), Set.of());
    }

    private static DeploymentManifest manifest() {
        String digest = HexFormat.of().formatHex(MutationCodec.blake3(new byte[] {1, 2, 3}));
        var artifact = new DeploymentManifest.Artifact(InventoryPolicy.Category.PLUGIN_JAR, digest, 3);
        return DeploymentManifest.create(new UUID(0, 7), new UUID(0, 8), 123, Map.of(FILE, artifact), null);
    }

    private static String location(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    public static final class CrashFixture {
        public static void main(String[] args) throws Exception {
            var stager = stager(Path.of(args[0]));
            DeploymentStaging.ContentSource source = (path, entry) -> new ByteArrayInputStream(new byte[] {1, 2, 3});
            if (args[1].equals("before")) {
                stager.stage(manifest(), source, CrashFixture::barrier);
            } else {
                stager.stage(manifest(), source);
                barrier();
            }
        }

        private static void barrier() {
            System.out.println("BARRIER");
            System.out.flush();
            try {
                new java.util.concurrent.CountDownLatch(1).await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
