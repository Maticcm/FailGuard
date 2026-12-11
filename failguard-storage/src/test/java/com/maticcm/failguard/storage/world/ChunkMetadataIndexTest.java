package com.maticcm.failguard.storage.world;

import static org.junit.jupiter.api.Assertions.*;

import com.maticcm.failguard.storage.fs.LockProbe;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ChunkMetadataIndexTest {
    private static final UUID WORLD = new UUID(0, 3);
    private static final String DIMENSION = "minecraft:overworld";
    @TempDir Path temp;

    @Test
    void rejectedSameJvmOpenPreservesCustodyAgainstAnIndependentProcess() throws Exception {
        try (var owner = ChunkMetadataIndex.open(temp)) {
            assertThrows(IOException.class, () -> ChunkMetadataIndex.open(temp));
            var probe = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", location(LockProbe.class), LockProbe.class.getName(),
                    temp.resolve("index.lock").toString()).redirectErrorStream(true).start();
            try {
                assertTrue(probe.waitFor(10, TimeUnit.SECONDS));
                assertEquals(0, probe.exitValue());
                assertEquals("HELD", probe.inputReader().readLine());
            } finally {
                probe.destroyForcibly();
            }
        }
    }

    @Test
    void persistsUpdatesAndCrossRegionSpatialQueriesIncludingNegativeCoordinates() throws IOException {
        var northWest = observation(-1, -1, 5);
        var negative = observation(-32, -32, 3);
        var origin = observation(0, 0, 1);
        var extreme = observation(Integer.MAX_VALUE, Integer.MIN_VALUE, 2);
        var firstRegion = ChunkMetadataIndex.Region.of(northWest.key());
        try (var index = ChunkMetadataIndex.open(temp)) {
            index.replace(firstRegion, List.of(northWest, negative));
            index.replace(ChunkMetadataIndex.Region.of(origin.key()), List.of(origin));
            index.replace(ChunkMetadataIndex.Region.of(extreme.key()), List.of(extreme));
            assertEquals(List.of(negative, northWest, origin),
                    index.query(WORLD, DIMENSION, -32, -32, 0, 0, 4, 3));
            assertEquals(List.of(extreme), index.query(WORLD, DIMENSION, Integer.MAX_VALUE, Integer.MIN_VALUE,
                    Integer.MAX_VALUE, Integer.MIN_VALUE, 1, 1));
            assertTrue(index.query(WORLD, "minecraft:the_nether", -32, -32, 0, 0, 4, 3).isEmpty());
            assertThrows(IOException.class, () -> index.query(WORLD, DIMENSION, -32, -32, 0, 0, 3, 3));
            assertThrows(IOException.class, () -> index.query(WORLD, DIMENSION, -32, -32, 0, 0, 4, 1));
        }
        try (var index = ChunkMetadataIndex.open(temp)) {
            var refreshed = observation(-1, -1, 9);
            index.update(firstRegion, List.of(refreshed), Set.of(negative.key()));
            assertEquals(List.of(refreshed, origin), index.query(WORLD, DIMENSION, -32, -32, 0, 0, 4, 2));
            assertThrows(IllegalArgumentException.class, () -> index.update(firstRegion, List.of(origin), Set.of()));
            assertThrows(IllegalArgumentException.class, () -> index.update(firstRegion,
                    List.of(refreshed), Set.of(refreshed.key())));
        }
    }

    @Test
    void corruptedDerivedIndexCanBeRebuiltFromCompleteObservations() throws IOException {
        var sample = observation(-1, 31, 5);
        var region = ChunkMetadataIndex.Region.of(sample.key());
        try (var index = ChunkMetadataIndex.open(temp)) {
            assertThrows(IOException.class, () -> ChunkMetadataIndex.open(temp));
            index.replace(region, List.of(sample));
            Path recorded = temp.resolve(region.id());
            byte[] corrupt = Files.readAllBytes(recorded);
            corrupt[corrupt.length - 1] ^= 1;
            Files.write(recorded, corrupt);
            assertThrows(IOException.class, () -> index.query(WORLD, DIMENSION, -1, 31, -1, 31, 1, 1));
            assertThrows(IOException.class, () -> index.update(region, List.of(sample), Set.of()));
            index.replace(region, List.of(sample));
            assertEquals(List.of(sample), index.query(WORLD, DIMENSION, -1, 31, -1, 31, 1, 1));
        }
    }

    @Test
    void rejectsCopiesOfIndexFilesAcrossRegionIdentity() throws IOException {
        var a = observation(0, 0, 1);
        var b = observation(32, 0, 2);
        var source = ChunkMetadataIndex.Region.of(a.key());
        var destination = ChunkMetadataIndex.Region.of(b.key());
        try (var index = ChunkMetadataIndex.open(temp)) {
            index.replace(source, List.of(a));
            Files.copy(temp.resolve(source.id()), temp.resolve(destination.id()));
            assertThrows(IOException.class, () -> index.query(WORLD, DIMENSION, 32, 0, 32, 0, 1, 1));
            assertThrows(IllegalArgumentException.class, () -> index.replace(source, List.of(a, a)));
        }
    }

    @Test
    void abruptProcessDeathSelectsTheOldOrNewCompleteRegion() throws Exception {
        var before = observation(0, 0, 1);
        var after = observation(0, 0, 2);
        var region = ChunkMetadataIndex.Region.of(before.key());
        for (String phase : List.of("before", "after")) {
            Path root = Files.createDirectory(temp.resolve(phase));
            try (var index = ChunkMetadataIndex.open(root)) {
                index.replace(region, List.of(before));
            }
            String classpath = String.join(java.io.File.pathSeparator,
                    location(CrashFixture.class), location(ChunkMetadataIndex.class),
                    location(org.bouncycastle.crypto.digests.Blake3Digest.class));
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", classpath, CrashFixture.class.getName(), root.toString(), phase)
                    .redirectErrorStream(true).start();
            try {
                assertTimeoutPreemptively(Duration.ofSeconds(15), () ->
                        assertEquals("BARRIER", process.inputReader().readLine()));
            } finally {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            }
            try (var reopened = ChunkMetadataIndex.open(root)) {
                assertEquals(List.of(phase.equals("before") ? before : after),
                        reopened.query(WORLD, DIMENSION, 0, 0, 0, 0, 1, 1));
            }
        }
    }

    private static String location(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    public static final class CrashFixture {
        public static void main(String[] args) throws Exception {
            var next = observation(0, 0, 2);
            var region = ChunkMetadataIndex.Region.of(next.key());
            try (var index = ChunkMetadataIndex.open(Path.of(args[0]))) {
                if (args[1].equals("before")) {
                    index.replace(region, List.of(next), CrashFixture::barrier);
                } else {
                    index.replace(region, List.of(next));
                    barrier();
                }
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

    private static ChunkMetadataIndex.Observation observation(int x, int z, int visits) {
        return new ChunkMetadataIndex.Observation(new ChunkPriority.Key(WORLD, DIMENSION, x, z),
                "1".repeat(64), visits, 1, 20_000, 10_000, 60, 30, 4096, true, true, false);
    }
}
