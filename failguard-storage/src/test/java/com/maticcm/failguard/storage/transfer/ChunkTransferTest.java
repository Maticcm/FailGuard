package com.maticcm.failguard.storage.transfer;

import static com.maticcm.failguard.storage.transfer.TransferCrashWriter.*;
import static org.junit.jupiter.api.Assertions.*;

import com.maticcm.failguard.storage.fs.LockProbe;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ChunkTransferTest {
    @TempDir Path temp;

    @Test
    void rejectedSameJvmOpenDoesNotLetAnIndependentProcessAcquireCustody() throws Exception {
        var plan = plan();
        Path lockFile = temp.resolve(plan.id()).resolve("transfer.lock");
        try (var owner = ChunkTransfer.open(temp, plan, 5)) {
            assertThrows(IOException.class, () -> ChunkTransfer.open(temp, plan, 5));
            assertEquals("HELD", probeLock(lockFile));
            assertEquals(List.of(), owner.verifiedChunks());
        }
        assertEquals("ACQUIRED", probeLock(lockFile));
    }

    private static String probeLock(Path file) throws Exception {
        var probe = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", location(LockProbe.class), LockProbe.class.getName(), file.toString())
                .redirectErrorStream(true).start();
        try {
            assertTrue(probe.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, probe.exitValue());
            return probe.inputReader().readLine();
        } finally {
            probe.destroyForcibly();
        }
    }

    @Test
    void acceptsOutOfOrderChunksAndDoesNotRequireResendingAValidDuplicate() throws IOException {
        var plan = plan();
        try (var transfer = ChunkTransfer.open(temp, plan, 5)) {
            assertEquals(ChunkTransfer.Receipt.FORCED_AND_STAGED, transfer.accept(1, SECOND));
            assertEquals(ChunkTransfer.Receipt.ALREADY_STAGED, transfer.accept(1, SECOND));
            assertEquals(List.of(1), transfer.verifiedChunks());
            assertThrows(IOException.class, transfer::stageArtifact);
            assertThrows(IOException.class, () -> transfer.accept(1, new byte[] {4, 6}));
            assertThrows(IOException.class, () -> transfer.accept(1, FIRST));
            assertThrows(IndexOutOfBoundsException.class, () -> transfer.accept(-1, SECOND));
            assertThrows(IOException.class, () -> ChunkTransfer.open(temp, plan, 5));
        }
        try (var resumed = ChunkTransfer.open(temp, plan, 5)) {
            assertEquals(List.of(1), resumed.verifiedChunks());
            assertEquals(ChunkTransfer.Receipt.FORCED_AND_STAGED, resumed.accept(0, FIRST));
            assertEquals(List.of(0, 1), resumed.verifiedChunks());
            Path file = resumed.stageArtifact();
            assertArrayEquals(COMPLETE, Files.readAllBytes(file));
            assertEquals(file, resumed.stageArtifact());
        }
    }

    @Test
    void rejectsPoisonedPersistedChunksAndTheWrongFullArtifactDigest() throws IOException {
        var plan = plan();
        try (var transfer = ChunkTransfer.open(temp, plan, 5)) {
            transfer.accept(0, FIRST);
            transfer.accept(1, SECOND);
            Path chunk = temp.resolve(plan.id()).resolve("chunk-0");
            Files.write(chunk, new byte[] {7, 8, 9});
            assertThrows(IOException.class, transfer::verifiedChunks);
            assertThrows(IOException.class, () -> transfer.accept(0, FIRST));
            assertThrows(IOException.class, transfer::stageArtifact);
        }
        var wrong = new ChunkTransfer.Plan(5, 3, digest(new byte[5]), plan.chunkDigests());
        assertNotEquals(plan.id(), wrong.id());
        try (var transfer = ChunkTransfer.open(temp, wrong, 5)) {
            assertEquals(List.of(), transfer.verifiedChunks());
            transfer.accept(0, FIRST);
            transfer.accept(1, SECOND);
            assertThrows(IOException.class, transfer::stageArtifact);
            assertFalse(Files.exists(temp.resolve(wrong.id()).resolve("artifact.staged")));
        }
    }

    @Test
    void capsPlansAndHandlesEmptyArtifactsAndCancellation() throws IOException {
        assertThrows(IllegalArgumentException.class, () -> ChunkTransfer.open(temp, plan(), 4));
        assertThrows(IllegalArgumentException.class, () -> new ChunkTransfer.Plan(5, 2, plan().digest(), plan().chunkDigests()));
        assertThrows(IllegalArgumentException.class, () -> new ChunkTransfer.Plan(0, Integer.MAX_VALUE,
                digest(new byte[0]), List.of()));
        var empty = new ChunkTransfer.Plan(0, 1, digest(new byte[0]), List.of());
        try (var receiver = ChunkTransfer.open(temp, empty, 0)) {
            Thread.currentThread().interrupt();
            try {
                assertThrows(InterruptedIOException.class, receiver::stageArtifact);
            } finally {
                Thread.interrupted();
            }
            assertEquals(0, Files.size(receiver.stageArtifact()));
        }
    }

    @Test
    void resumesAfterActualProcessDeathAtEveryPublicationBoundary() throws Exception {
        for (String phase : List.of("chunk-before", "chunk-after", "artifact-before", "artifact-after")) {
            Path root = Files.createDirectory(temp.resolve(phase));
            String classpath = String.join(java.io.File.pathSeparator,
                    location(TransferCrashWriter.class), location(ChunkTransfer.class),
                    location(org.bouncycastle.crypto.digests.Blake3Digest.class));
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", classpath, TransferCrashWriter.class.getName(), root.toString(), phase)
                    .redirectErrorStream(true).start();
            var plan = plan();
            try {
                assertTimeoutPreemptively(Duration.ofSeconds(15), () ->
                        assertEquals("BARRIER", process.inputReader().readLine()));
                assertThrows(IOException.class, () -> ChunkTransfer.open(root, plan, 5));
            } finally {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            }

            Path directory = root.resolve(plan.id());
            assertEquals(phase.endsWith("before"), Files.exists(directory.resolve("write.part")));
            assertEquals(phase.equals("artifact-after"), Files.exists(directory.resolve("artifact.staged")));
            try (var resumed = ChunkTransfer.open(root, plan, 5)) {
                if (phase.equals("chunk-before")) {
                    assertEquals(List.of(), resumed.verifiedChunks());
                    resumed.accept(0, FIRST);
                    resumed.accept(1, SECOND);
                } else if (phase.equals("chunk-after")) {
                    assertEquals(List.of(0), resumed.verifiedChunks());
                    resumed.accept(1, SECOND);
                } else {
                    assertEquals(List.of(0, 1), resumed.verifiedChunks());
                }
                assertArrayEquals(COMPLETE, Files.readAllBytes(resumed.stageArtifact()));
                assertFalse(Files.exists(directory.resolve("write.part")));
            }
        }
    }

    private static String location(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }
}
