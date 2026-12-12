package com.maticcm.failguard.storage.sync;

import static org.junit.jupiter.api.Assertions.*;

import com.maticcm.failguard.storage.MutationCodec;
import com.maticcm.failguard.storage.content.ContentCatalog;
import com.maticcm.failguard.storage.reconcile.DirectoryWatchHints;
import com.maticcm.failguard.storage.reconcile.DirtyReconciliation;
import com.maticcm.failguard.storage.transfer.ChunkTransfer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DeploymentPipelineTest {
    @TempDir Path temp;
    private static final UUID NODE = new UUID(0, 1);
    private static final UUID DEPLOYMENT = new UUID(0, 2);
    private static final ArtifactPath PLUGIN = new ArtifactPath("plugins/one.jar");
    private static final ArtifactPath OLD = new ArtifactPath("plugins/Old/data.db");
    private static final ArtifactPath RENAMED = new ArtifactPath("plugins/New/data.db");
    private static final ArtifactPath COPY = new ArtifactPath("plugins/two.jar");
    private static final int CHUNK = 64 * 1024;

    @BeforeEach
    void usePhysicalFixtureDirectory() throws IOException {
        temp = temp.toRealPath();
    }

    @Test
    void reconcilesTransfersResumesReusesAndStagesVerifiedGenerations() throws Exception {
        Path source = Files.createDirectory(temp.resolve("source"));
        Path catalog = Files.createDirectory(temp.resolve("catalog"));
        Path transfer = Files.createDirectory(temp.resolve("transfer"));
        Path staged = Files.createDirectory(temp.resolve("staged"));
        Path state = Files.createDirectory(temp.resolve("state"));
        byte[] plugin = new byte[2 * CHUNK + 1];
        new Random(19).nextBytes(plugin);
        byte[] data = {7, 1};
        write(source, PLUGIN, plugin);
        write(source, OLD, data);
        write(source, new ArtifactPath("server.properties"), new byte[]{8});
        write(source, new ArtifactPath("world/region/r.0.0.mca"), new byte[]{9});
        var policy = new InventoryPolicy(Set.of(new ArtifactPath("world")), Set.of(PLUGIN, OLD, RENAMED, COPY), Set.of());
        var pipeline = pipeline(policy, catalog, staged, transfer);
        var approvals = Map.of(PLUGIN, digest(plugin), OLD, digest(data));
        DeploymentManifest first;
        try (var queue = DirtyReconciliation.open(state)) {
            first = pipeline.reconcile(queue, source, NODE, DEPLOYMENT, 1, null, approvals, Set.of()).orElseThrow();
            assertEquals(Set.of(PLUGIN, OLD), first.entries().keySet());
            assertTrue(pipeline.reconcile(queue, source, NODE, DEPLOYMENT, 2, first.id(), approvals, Set.of()).isEmpty());
        }

        // A prior receiver had already saved the middle chunk out of order.
        var chunkPlan = new ChunkTransfer.Plan(plugin.length, CHUNK, digest(plugin), List.of(
                digest(Arrays.copyOfRange(plugin, 0, CHUNK)),
                digest(Arrays.copyOfRange(plugin, CHUNK, 2 * CHUNK)),
                digest(Arrays.copyOfRange(plugin, 2 * CHUNK, plugin.length))));
        try (var partial = ChunkTransfer.open(transfer, chunkPlan, plugin.length)) {
            partial.accept(1, Arrays.copyOfRange(plugin, CHUNK, 2 * CHUNK));
        }
        byte[] corrupted = plugin.clone();
        corrupted[0] ^= 1;
        write(source, PLUGIN, corrupted);
        assertThrows(IOException.class, () -> pipeline.stage(first.id(), null, List.of(first.id()), source, 999_999));
        assertFalse(Files.exists(staged.resolve(first.id())));
        try (var partial = ChunkTransfer.open(transfer, chunkPlan, plugin.length)) {
            assertEquals(List.of(1), partial.verifiedChunks());
        }

        write(source, PLUGIN, plugin);
        // The out-of-order chunk costs no download bytes. Include the additional artifact in the same allowance.
        var a = pipeline.stage(first.id(), null, List.of(first.id()), source, CHUNK + 1 + data.length);
        assertArrayEquals(plugin, Files.readAllBytes(a.directory().resolve(PLUGIN.value())));
        assertArrayEquals(data, Files.readAllBytes(a.directory().resolve(OLD.value())));
        try (var resumed = ChunkTransfer.open(transfer, chunkPlan, plugin.length)) {
            assertEquals(List.of(0, 1, 2), resumed.verifiedChunks());
        }

        Files.delete(source.resolve(OLD.value()));
        Files.delete(source.resolve("plugins/Old"));
        write(source, RENAMED, data);
        write(source, COPY, plugin);
        var nextApprovals = Map.of(PLUGIN, digest(plugin), RENAMED, digest(data), COPY, digest(plugin));
        DeploymentManifest second;
        try (var queue = DirtyReconciliation.open(state)) {
            assertThrows(IOException.class,
                    () -> pipeline.reconcile(queue, source, NODE, DEPLOYMENT, 2, first.id(), nextApprovals, Set.of()));
            second = pipeline.reconcile(queue, source, NODE, DEPLOYMENT, 2, first.id(), nextApprovals,
                    Set.of(OLD)).orElseThrow();
            assertTrue(second.entries().get(OLD).deleted());
            assertEquals(first.id(), second.parent());
            queue.request(DirtyReconciliation.Reason.PERIODIC);
            assertEquals(second.id(), pipeline.reconcile(queue, source, NODE, DEPLOYMENT, 99, second.id(),
                    nextApprovals, Set.of()).orElseThrow().id());
        }
        // Zero budget proves the new paths can be assembled from the installed generation.
        var b = pipeline.stage(second.id(), first.id(), List.of(second.id()), source, 0);
        assertEquals(3, pipeline.verify(second.id()).files());
        assertArrayEquals(plugin, Files.readAllBytes(b.directory().resolve(COPY.value())));
        assertArrayEquals(data, Files.readAllBytes(b.directory().resolve(RENAMED.value())));
        assertTrue(Files.notExists(b.directory().resolve(OLD.value())));
        assertTrue(Files.exists(a.directory().resolve(OLD.value())));
        assertThrows(IllegalArgumentException.class,
                () -> pipeline.stage(first.id(), second.id(), List.of(first.id()), source, 999_999));
    }

    @Test
    void cancelledDiscoveryKeepsTheDurableClaimAndPublishesOnlyOnRetry() throws Exception {
        Path source = Files.createDirectory(temp.resolve("source"));
        Path catalog = Files.createDirectory(temp.resolve("catalog"));
        Path transfer = Files.createDirectory(temp.resolve("transfer"));
        Path staged = Files.createDirectory(temp.resolve("staged"));
        Path state = Files.createDirectory(temp.resolve("state"));
        var pipeline = pipeline(singlePluginPolicy(), catalog, staged, transfer);
        try (var queue = DirtyReconciliation.open(state)) {
            Thread.currentThread().interrupt();
            try {
                assertThrows(InterruptedIOException.class, () -> pipeline.reconcile(
                        queue, source, NODE, DEPLOYMENT, 1, null, Map.of(), Set.of()));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            assertTrue(Files.isRegularFile(state.resolve("reconcile.dirty")));
            try (var files = Files.list(catalog)) {
                assertEquals(0, files.count());
            }
            var manifest = pipeline.reconcile(queue, source, NODE, DEPLOYMENT, 1, null, Map.of(), Set.of())
                    .orElseThrow();
            assertEquals(1, manifest.generation());
            assertTrue(manifest.entries().isEmpty());
            assertFalse(Files.exists(state.resolve("reconcile.dirty")));
        }
    }

    @Test
    void stagesDirectoryToFileAndFileToDirectoryChangesWithoutDeletingRetainedBytes() throws Exception {
        Path source = Files.createDirectory(temp.resolve("source"));
        Path catalog = Files.createDirectory(temp.resolve("catalog"));
        Path transfer = Files.createDirectory(temp.resolve("transfer"));
        Path staged = Files.createDirectory(temp.resolve("staged"));
        Path state = Files.createDirectory(temp.resolve("state"));
        byte[] content = {7, 9};
        // Both candidate names are in a plugin-owned subtree and can carry approved data.
        var directoryMember = new ArtifactPath("plugins/Example/Old/data.db");
        var rootMember = new ArtifactPath("plugins/Example/Old");
        var policy = new InventoryPolicy(Set.of(), Set.of(directoryMember, rootMember), Set.of());
        write(source, directoryMember, content);
        var pipeline = pipeline(policy, catalog, staged, transfer);
        try (var queue = DirtyReconciliation.open(state)) {
            var first = pipeline.reconcile(queue, source, NODE, DEPLOYMENT, 1, null,
                    Map.of(directoryMember, digest(content)), Set.of()).orElseThrow();
            var a = pipeline.stage(first.id(), null, List.of(first.id()), source, content.length);
            Files.delete(source.resolve(directoryMember.value()));
            Files.delete(source.resolve(rootMember.value()));
            write(source, rootMember, content);
            queue.request(DirtyReconciliation.Reason.PERIODIC);
            var second = pipeline.reconcile(queue, source, NODE, DEPLOYMENT, 2, first.id(),
                    Map.of(rootMember, digest(content)), Set.of(directoryMember)).orElseThrow();
            var b = pipeline.stage(second.id(), first.id(), List.of(second.id()), source, 0);
            assertArrayEquals(content, Files.readAllBytes(b.directory().resolve(rootMember.value())));
            assertTrue(Files.isRegularFile(a.directory().resolve(directoryMember.value())));
            Files.delete(source.resolve(rootMember.value()));
            write(source, directoryMember, content);
            queue.request(DirtyReconciliation.Reason.PERIODIC);
            var third = pipeline.reconcile(queue, source, NODE, DEPLOYMENT, 3, second.id(),
                    Map.of(directoryMember, digest(content)), Set.of(rootMember)).orElseThrow();
            var c = pipeline.stage(third.id(), second.id(), List.of(third.id()), source, 0);
            assertArrayEquals(content, Files.readAllBytes(c.directory().resolve(directoryMember.value())));
            assertTrue(Files.isRegularFile(b.directory().resolve(rootMember.value())));
        }
    }

    @Test
    void filesystemWatchRequestsReconciliationAndPublishesTheExactNewBytes() throws Exception {
        Path source = Files.createDirectory(temp.resolve("source"));
        Path catalog = Files.createDirectory(temp.resolve("catalog"));
        Path transfer = Files.createDirectory(temp.resolve("transfer"));
        Path staged = Files.createDirectory(temp.resolve("staged"));
        Path state = Files.createDirectory(temp.resolve("state"));
        byte[] before = {1, 2, 3};
        byte[] after = {4, 5, 6};
        write(source, PLUGIN, before);
        var pipeline = pipeline(singlePluginPolicy(), catalog, staged, transfer);
        try (var queue = DirtyReconciliation.open(state);
                var hints = new DirectoryWatchHints(source, 8, 32, 128, Duration.ofMinutes(5), queue)) {
            var first = pipeline.reconcile(queue, source, NODE, DEPLOYMENT, 1, null,
                    Map.of(PLUGIN, digest(before)), Set.of()).orElseThrow();
            pipeline.stage(first.id(), null, List.of(first.id()), source, before.length);
            write(source, PLUGIN, after);
            var revised = assertTimeoutPreemptively(Duration.ofSeconds(8), () -> {
                while (true) {
                    hints.poll(32, 100);
                    var candidate = pipeline.reconcile(queue, source, NODE, DEPLOYMENT, 2, first.id(),
                            Map.of(PLUGIN, digest(after)), Set.of());
                    if (candidate.isPresent()) {
                        return candidate.orElseThrow();
                    }
                    Thread.sleep(10);
                }
            });
            assertEquals(first.id(), revised.parent());
            var target = pipeline.stage(revised.id(), first.id(), List.of(revised.id()), source, after.length);
            assertArrayEquals(after, Files.readAllBytes(target.directory().resolve(PLUGIN.value())));
        }
    }

    @Test
    void resumesWholePipelineAfterReceiverProcessDies() throws Exception {
        Path source = Files.createDirectory(temp.resolve("source"));
        Path catalog = Files.createDirectory(temp.resolve("catalog"));
        Path transfer = Files.createDirectory(temp.resolve("transfer"));
        Path staged = Files.createDirectory(temp.resolve("staged"));
        Path state = Files.createDirectory(temp.resolve("state"));
        byte[] plugin = new byte[CHUNK + 1];
        new Random(20).nextBytes(plugin);
        write(source, PLUGIN, plugin);
        var pipeline = pipeline(singlePluginPolicy(), catalog, staged, transfer);
        String id;
        try (var queue = DirtyReconciliation.open(state)) {
            id = pipeline.reconcile(queue, source, NODE, DEPLOYMENT, 1, null,
                    Map.of(PLUGIN, digest(plugin)), Set.of()).orElseThrow().id();
        }
        String classpath = String.join(java.io.File.pathSeparator,
                location(CrashReceiver.class), location(DeploymentPipeline.class),
                location(org.bouncycastle.crypto.digests.Blake3Digest.class));
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, CrashReceiver.class.getName(), temp.toString(), id).redirectErrorStream(true).start();
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(15), () ->
                    assertEquals("BARRIER", process.inputReader().readLine()));
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        }
        assertFalse(Files.exists(staged.resolve(id)));
        var chunkPlan = new ChunkTransfer.Plan(plugin.length, CHUNK, digest(plugin), List.of(
                digest(Arrays.copyOfRange(plugin, 0, CHUNK)), digest(Arrays.copyOfRange(plugin, CHUNK, plugin.length))));
        try (var partial = ChunkTransfer.open(transfer, chunkPlan, plugin.length)) {
            assertEquals(List.of(0), partial.verifiedChunks());
        }
        var reopened = pipeline(singlePluginPolicy(), catalog, staged, transfer);
        var exhausted = assertThrows(IOException.class,
                () -> reopened.stage(id, null, List.of(id), source, 0));
        assertEquals("Deployment exceeds the remaining download budget", exhausted.getMessage());
        assertFalse(Files.exists(staged.resolve(id)));
        try (var partial = ChunkTransfer.open(transfer, chunkPlan, plugin.length)) {
            assertEquals(List.of(0), partial.verifiedChunks());
        }
        var ready = reopened.stage(id, null, List.of(id), source, 1);
        var checked = reopened.verify(id);
        assertEquals(ready.members(), checked.members());
        assertEquals(DeploymentStaging.Durability.FILES_FORCED_AND_ATOMICALLY_PUBLISHED, ready.durability());
        assertEquals(DeploymentStaging.Durability.VERIFIED_ONLY, checked.durability());
        assertArrayEquals(plugin, Files.readAllBytes(ready.directory().resolve(PLUGIN.value())));
    }

    @Test
    void stagesVerifiedRetainedContentWithMissingSourceFilesAndZeroBudget() throws Exception {
        Path source = Files.createDirectory(temp.resolve("source"));
        Path manifestCatalog = Files.createDirectory(temp.resolve("catalog"));
        Path transfer = Files.createDirectory(temp.resolve("transfer"));
        Path staged = Files.createDirectory(temp.resolve("staged"));
        Path state = Files.createDirectory(temp.resolve("state"));
        Path retainedRoot = Files.createDirectory(temp.resolve("retained"));
        byte[] plugin = {3, 5, 7};
        var content = new ContentCatalog.Blob(digest(plugin), plugin.length);
        write(source, PLUGIN, plugin);
        write(source, COPY, plugin);
        var pipeline = pipeline(new InventoryPolicy(Set.of(), Set.of(PLUGIN, COPY), Set.of()),
                manifestCatalog, staged, transfer);
        String id;
        try (var queue = DirtyReconciliation.open(state)) {
            id = pipeline.reconcile(queue, source, NODE, DEPLOYMENT, 1, null,
                    Map.of(PLUGIN, content.digest(), COPY, content.digest()), Set.of()).orElseThrow().id();
        }
        Files.delete(source.resolve(PLUGIN.value()));
        Files.delete(source.resolve(COPY.value()));
        assertThrows(IOException.class, () -> pipeline.stage(id, null, List.of(id), source, 0));
        String retainedId = "a".repeat(64);
        try (var catalog = ContentCatalog.open(retainedRoot, 4, 8, 24)) {
            catalog.put(content, new ByteArrayInputStream(plugin));
            catalog.retain(retainedId, List.of(content));
            try (var pin = catalog.pin(retainedId)) {
                Path blob = retainedRoot.resolve("blobs").resolve(content.digest());
                Files.write(blob, new byte[] {1, 2, 3});
                assertThrows(IOException.class,
                        () -> pipeline.stageWithRetainedContent(id, null, List.of(id), source, 0, pin));
                assertTrue(Files.notExists(staged.resolve(id)));
                Files.write(blob, plugin);
                var verified = pipeline.stageWithRetainedContent(id, null, List.of(id), source, 0, pin);
                assertArrayEquals(plugin, Files.readAllBytes(verified.directory().resolve(PLUGIN.value())));
                assertArrayEquals(plugin, Files.readAllBytes(verified.directory().resolve(COPY.value())));
                assertEquals(verified.members(), pipeline.verify(id).members());
            }
            assertEquals(1, catalog.inspect().references());
        }
        try (var objects = Files.list(transfer)) {
            assertEquals(0, objects.count());
        }
    }

    private static InventoryPolicy singlePluginPolicy() {
        return new InventoryPolicy(Set.of(), Set.of(PLUGIN), Set.of());
    }

    private static String location(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    public static final class CrashReceiver {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]);
            var worker = pipeline(singlePluginPolicy(), root.resolve("catalog"), root.resolve("staged"),
                    root.resolve("transfer"));
            worker.stage(args[1], null, List.of(args[1]), root.resolve("source"), 999_999, () -> {
                System.out.println("BARRIER");
                System.out.flush();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
        }
    }

    private static DeploymentPipeline pipeline(InventoryPolicy policy, Path catalog, Path staged, Path transfer)
            throws IOException {
        return new DeploymentPipeline(policy, new LocalManifestStore(catalog), staged, transfer,
                100, 8, 999_999, 999_999);
    }

    private static void write(Path root, ArtifactPath path, byte[] bytes) throws IOException {
        Path file = root.resolve(path.value());
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
    }

    private static String digest(byte[] bytes) {
        return HexFormat.of().formatHex(MutationCodec.blake3(bytes));
    }
}
