package com.maticcm.failguard.storage;

import static com.maticcm.failguard.storage.TickJournal.State.*;
import static org.junit.jupiter.api.Assertions.*;

import com.maticcm.failguard.storage.fs.LockProbe;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

class TickJournalTest {
    static final UUID STREAM = new UUID(0, 1);
    @TempDir Path temp;

    @Test
    void rejectedDuplicateWriterPreservesTheOriginalProcessLock() throws Exception {
        var path = temp.resolve("journal.wal");
        var alias = temp.resolve("linked.wal");
        try (var journal = open(path)) {
            journal.adoptEpoch(1);
            assertThrows(IOException.class, () -> open(path));
            assertEquals("HELD", journalLockState(path));

            Files.createLink(alias, path);
            assertThrows(IOException.class, () -> open(alias));
            assertEquals("HELD", journalLockState(path));
        }
        assertEquals("ACQUIRED", journalLockState(path));
        try (var reopened = open(alias)) {
            reopened.prepare(transfer(1, 1, 0, 7, 3));
        }
    }

    private static String journalLockState(Path journal) throws Exception {
        var probe = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", location(LockProbe.class), LockProbe.class.getName(), journal.toString())
                .redirectErrorStream(true).start();
        try {
            assertTrue(probe.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, probe.exitValue());
            return probe.inputReader().readLine();
        } finally {
            if (probe.isAlive()) {
                probe.destroyForcibly();
                assertTrue(probe.waitFor(10, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "FAILGUARD_TEST_JOURNAL_TMPFS", matches = ".+")
    void realDiskExhaustionWithholdsReceiptAndPreservesCommittedPrefix() throws Exception {
        int capacity = 2 * 1024 * 1024;
        var filesystem = Path.of(System.getenv("FAILGUARD_TEST_JOURNAL_TMPFS")).toRealPath();
        var space = Files.getFileStore(filesystem);
        assertEquals("tmpfs", space.type());
        assertEquals(capacity, space.getTotalSpace());
        assertEquals(capacity, space.getUsableSpace());
        try (var members = Files.list(filesystem)) {
            assertEquals(0, members.count());
        }
        var path = filesystem.resolve("journal.wal");
        var pressure = filesystem.resolve("test-pressure");
        var baseline = transfer(1, 1, 0, 7, 3);
        var next = new TickMutation(STREAM, new UUID(0, 12), 1, 2, 1, new byte[16 * 1024]);
        var signingKeys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] committed;
        try {
            try (var journal = open(path)) {
                journal.adoptEpoch(1);
                var standby = new StandbyPrepare(journal, signingKeys.getPrivate());
                assertTrue(standby.prepare(baseline).verifies(baseline, signingKeys.getPublic()));
                journal.recordDecision(1, baseline.operation(), COMMITTED);
                committed = Files.readAllBytes(path);
                assertThrows(IOException.class, () -> Files.write(pressure, new byte[capacity],
                        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE));
                assertEquals(0, space.getUsableSpace());
                assertThrows(IOException.class, () -> standby.prepare(next));
                assertTrue(Files.size(path) > committed.length, "Expected a partially written journal frame");
                assertThrows(IllegalStateException.class, journal::pending);
            }
            try (var reopened = open(path)) {
                assertArrayEquals(committed, Files.readAllBytes(path));
                assertEquals(List.of(baseline), reopened.replayAfter(0));
                assertTrue(reopened.pending().isEmpty());
            }
        } finally {
            Files.deleteIfExists(pressure);
        }
        try (var reopened = open(path)) {
            var receipt = new StandbyPrepare(reopened, signingKeys.getPrivate()).prepare(next);
            assertTrue(receipt.verifies(next, signingKeys.getPublic()));
            assertEquals(next, reopened.pending().orElseThrow());
            assertEquals(List.of(baseline), reopened.replayAfter(0));
        }
    }

    @Test
    void deterministicCodecAndOfficialBlake3Vector() {
        var record = transfer(1, 1, 0, 7, 3);
        byte[] encoded = MutationCodec.encode(record);
        assertEquals(record, MutationCodec.decode(encoded));
        assertArrayEquals(encoded, MutationCodec.encode(MutationCodec.decode(encoded)));
        record.payload()[0] = 99;
        assertArrayEquals(encoded, MutationCodec.encode(record));
        assertEquals("af1349b9f5f9a1a6a0404dea36dcc9499bcb25c9adc112b7cc9a93cae41f3262",
                HexFormat.of().formatHex(MutationCodec.blake3(new byte[0])));
        assertThrows(IllegalArgumentException.class, () -> MutationCodec.decode(new byte[64]));
    }

    @Test
    void replayConservesItemsInBothDirectionsAndCanRepeat() throws Exception {
        Path path = temp.resolve("replay.wal");
        var take = transfer(1, 1, 0, 7, 3);
        var returnItems = transfer(1, 2, 1, 9, 1);
        try (var journal = open(path)) {
            journal.adoptEpoch(1);
            journal.prepare(take);
            assertEquals(List.of(), journal.replayAfter(0));
            journal.recordDecision(1, take.operation(), COMMITTED);
            assertEquals(COMMITTED, journal.prepare(take));
            journal.recordDecision(1, take.operation(), COMMITTED);
            journal.prepare(returnItems);
            journal.recordDecision(1, returnItems.operation(), COMMITTED);
        }
        try (var recovered = open(path)) {
            var inventory = new InventoryPair(10, 0);
            inventory = replay(inventory, recovered.replayAfter(0));
            assertEquals(new InventoryPair(9, 1), inventory);
            assertEquals(inventory, replay(inventory, recovered.replayAfter(0)));
            assertEquals(List.of(returnItems), recovered.replayAfter(1));
            assertThrows(IllegalArgumentException.class, () -> recovered.replayAfter(3));
        }
    }

    @Test
    void fencesStaleOwnersAndRejectsConflictingOrOutOfOrderWrites() throws Exception {
        try (var journal = open(temp.resolve("fence.wal"))) {
            var take = transfer(1, 1, 0, 7, 3);
            journal.adoptEpoch(1);
            assertThrows(IllegalStateException.class, () -> journal.prepare(transfer(1, 2, 1, 5, 5)));
            journal.prepare(take);
            assertEquals(PREPARED, journal.prepare(take));
            assertThrows(IllegalArgumentException.class, () -> journal.prepare(transfer(1, 1, 0, 5, 5)));
            assertThrows(IllegalStateException.class, () -> journal.adoptEpoch(2));
            journal.recordDecision(1, take.operation(), ABORTED);
            assertThrows(IllegalStateException.class, () -> journal.recordDecision(1, take.operation(), COMMITTED));
            journal.adoptEpoch(2);
            assertThrows(IllegalStateException.class, () -> journal.prepare(take));
            assertThrows(IllegalStateException.class, () -> journal.prepare(new TickMutation(STREAM, new UUID(2, 1), 2, 1, 0, new byte[0])));
            assertEquals(List.of(), journal.replayAfter(0));
            assertEquals(PREPARED, journal.prepare(transfer(2, 2, 0, 6, 4)));
        }
    }

    @Test
    void recoversEveryTruncationOfFinalDecisionAndRejectsCompleteCorruption() throws Exception {
        Path path = temp.resolve("cut.wal");
        var take = transfer(1, 1, 0, 7, 3);
        long preparedSize;
        try (var journal = open(path)) {
            journal.adoptEpoch(1);
            journal.prepare(take);
            preparedSize = Files.size(path);
            journal.recordDecision(1, take.operation(), COMMITTED);
        }
        byte[] intact = Files.readAllBytes(path);
        for (int end = (int) preparedSize; end < intact.length; end++) {
            Files.write(path, java.util.Arrays.copyOf(intact, end));
            try (var recovered = open(path)) {
                assertEquals(PREPARED, recovered.state(take.operation()));
                assertEquals(List.of(), recovered.replayAfter(0));
                assertEquals(preparedSize, Files.size(path));
            }
        }
        intact[intact.length - 1] ^= 1;
        Files.write(path, intact);
        assertThrows(java.io.IOException.class, () -> open(path));
        assertEquals(intact.length, Files.size(path));
    }

    @Test
    void reservesDecisionSpaceAndBoundsWorkerAdmission() throws Exception {
        Path path = temp.resolve("cap.wal");
        try (var small = TickJournal.open(path, STREAM, 100)) {
            small.adoptEpoch(1);
            assertThrows(java.io.IOException.class, () -> small.prepare(transfer(1, 1, 0, 7, 3)));
        }
        var journal = open(path);
        var worker = new JournalWorker(journal, 1);
        java.util.concurrent.CompletionStage<TickJournal.State> accepted;
        try {
            synchronized (journal) {
                worker.adoptEpoch(1);
                accepted = worker.prepare(transfer(1, 1, 0, 7, 3));
                var rejected = worker.prepare(transfer(1, 2, 0, 6, 4));
                assertInstanceOf(java.util.concurrent.RejectedExecutionException.class,
                        assertThrows(java.util.concurrent.ExecutionException.class,
                                () -> rejected.toCompletableFuture().get(2, TimeUnit.SECONDS)).getCause());
            }
            assertEquals(PREPARED, accepted.toCompletableFuture().get(5, TimeUnit.SECONDS));
        } finally {
            worker.closeAsync().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void abruptProcessDeathAtDurabilityBarriers() throws Exception {
        var take = transfer(1, 1, 0, 7, 3);
        for (String stage : List.of("before-prepare", "after-prepare", "after-commit")) {
            Path path = temp.resolve(stage + ".wal");
            String classpath = String.join(java.io.File.pathSeparator,
                    location(CrashWriter.class), location(TickJournal.class),
                    location(org.bouncycastle.crypto.digests.Blake3Digest.class));
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", classpath, CrashWriter.class.getName(), path.toString(), stage)
                    .redirectErrorStream(true).start();
            try {
                assertTimeoutPreemptively(Duration.ofSeconds(15), () ->
                        assertEquals("BARRIER", process.inputReader().readLine()));
            } finally {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            }
            try (var recovered = open(path)) {
                switch (stage) {
                    case "before-prepare" -> assertNull(recovered.state(take.operation()));
                    case "after-prepare" -> {
                        assertEquals(PREPARED, recovered.state(take.operation()));
                        assertEquals(PREPARED, recovered.prepare(take));
                    }
                    case "after-commit" -> assertEquals(COMMITTED, recovered.prepare(take));
                    default -> fail(stage);
                }
                var expected = stage.equals("after-commit") ? new InventoryPair(7, 3) : new InventoryPair(10, 0);
                assertEquals(expected, replay(new InventoryPair(10, 0), recovered.replayAfter(0)));
            }
        }
    }

    private static String location(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    static TickJournal open(Path path) throws Exception {
        return TickJournal.open(path, STREAM, TickJournal.DEFAULT_LIMIT);
    }

    static TickMutation transfer(long epoch, long tick, long parent, int chest, int player) {
        return new TickMutation(STREAM, new UUID(0, tick + 10), epoch, tick, parent,
                ByteBuffer.allocate(8).putInt(chest).putInt(player).array());
    }

    private static InventoryPair replay(InventoryPair inventory, List<TickMutation> records) {
        for (TickMutation record : records) {
            var bytes = ByteBuffer.wrap(record.payload());
            var next = new InventoryPair(bytes.getInt(), bytes.getInt());
            assertEquals(inventory.chest() + inventory.player(), next.chest() + next.player());
            inventory = next;
        }
        return inventory;
    }

    private record InventoryPair(int chest, int player) {
    }
}
