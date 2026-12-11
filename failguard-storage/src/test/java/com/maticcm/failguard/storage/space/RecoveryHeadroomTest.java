package com.maticcm.failguard.storage.space;

import static com.maticcm.failguard.storage.space.RecoveryHeadroom.Work.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

class RecoveryHeadroomTest {
    @TempDir Path temp;

    @Test
    void keepsRecoveryAndSafetyFloorsUnderConcurrentOptionalAndRequiredCharges() throws IOException {
        var usable = new AtomicLong(100);
        var headroom = new RecoveryHeadroom(new RecoveryHeadroom.Limits(10, 30, 2),
                () -> new RecoveryHeadroom.Space(200, usable.get()));
        assertEquals(60, headroom.snapshot().backgroundAvailable());
        try (var optional = headroom.reserve(BACKGROUND, 60).orElseThrow()) {
            assertEquals(60, optional.bytes());
            assertEquals(Optional.empty(), headroom.reserve(BACKGROUND, 1));
            try (var mandatory = headroom.reserve(REQUIRED, 30).orElseThrow()) {
                assertEquals(30, mandatory.bytes());
                assertEquals(0, headroom.snapshot().requiredAvailable());
                assertEquals(Optional.empty(), headroom.reserve(REQUIRED, 1));
            }
            usable.set(60);
            assertEquals(0, headroom.snapshot().requiredAvailable());
            assertEquals(Optional.empty(), headroom.reserve(REQUIRED, 1));
        }
        assertEquals(20, headroom.snapshot().backgroundAvailable());
    }

    @Test
    void allocationProgressPreservesRequiredCapacityDuringAnOpenBackgroundWrite() throws IOException {
        var usable = new AtomicLong(100);
        var budget = new RecoveryHeadroom(new RecoveryHeadroom.Limits(10, 30, 2),
                () -> new RecoveryHeadroom.Space(100, usable.get()));
        try (var background = budget.reserve(BACKGROUND, 60).orElseThrow()) {
            usable.set(60);
            assertEquals(Optional.empty(), budget.reserve(REQUIRED, 30));
            background.recordAllocated(40);
            background.recordAllocated(40);
            assertEquals(20, budget.snapshot().backgroundReserved());
            assertEquals(30, budget.snapshot().requiredAvailable());
            assertThrows(IllegalArgumentException.class, () -> background.recordAllocated(39));
            assertThrows(IllegalArgumentException.class, () -> background.recordAllocated(61));
            assertEquals(Optional.empty(), budget.reserve(BACKGROUND, 1));
            try (var required = budget.reserve(REQUIRED, 30).orElseThrow()) {
                usable.set(50);
                required.recordAllocated(10);
                assertEquals(20, budget.snapshot().requiredReserved());
                assertEquals(0, budget.snapshot().requiredAvailable());
            }
            assertEquals(20, budget.snapshot().requiredAvailable());
            background.close();
            assertThrows(IllegalStateException.class, () -> background.recordAllocated(40));
        }
        assertEquals(40, budget.snapshot().requiredAvailable());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "FAILGUARD_TEST_HEADROOM_TMPFS", matches = ".+")
    void actualFilesystemAllocationsLeaveReservedRecoveryCapacityAvailable() throws IOException {
        Path filesystem = Path.of(System.getenv("FAILGUARD_TEST_HEADROOM_TMPFS")).toRealPath();
        var store = Files.getFileStore(filesystem);
        assertEquals("tmpfs", store.type());
        assertEquals(2L * 1024 * 1024, store.getTotalSpace());
        try (var entries = Files.list(filesystem)) {
            assertEquals(0, entries.count());
        }
        long recovery = 128 * 1024;
        var budget = new RecoveryHeadroom(filesystem, new RecoveryHeadroom.Limits(4096, recovery, 2));
        var before = budget.snapshot();
        try (var background = budget.reserve(BACKGROUND, before.backgroundAvailable()).orElseThrow()) {
            Path file = Files.createFile(filesystem.resolve("allocation"));
            try {
                byte[] content = new byte[64 * 1024];
                Files.write(file, content);
                long physical = before.filesystem().usableBytes() - budget.snapshot().filesystem().usableBytes();
                assertTrue(physical > 0);
                assertEquals(Optional.empty(), budget.reserve(REQUIRED, recovery));
                background.recordAllocated(physical);
                try (var mandatory = budget.reserve(REQUIRED, recovery).orElseThrow()) {
                    assertEquals(recovery, mandatory.bytes());
                    assertEquals(0, budget.snapshot().requiredAvailable());
                }
            } finally {
                Files.delete(file);
            }
        }
        assertEquals(before.requiredAvailable(), budget.snapshot().requiredAvailable());
    }

    @Test
    void onlyOneCallerCanReserveTheRemainingBytes() throws Exception {
        var headroom = new RecoveryHeadroom(new RecoveryHeadroom.Limits(10, 30, 2),
                () -> new RecoveryHeadroom.Space(100, 100));
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { start.await(); return headroom.reserve(BACKGROUND, 60); });
            var b = pool.submit(() -> { start.await(); return headroom.reserve(BACKGROUND, 60); });
            start.countDown();
            var first = a.get(5, TimeUnit.SECONDS);
            var second = b.get(5, TimeUnit.SECONDS);
            assertNotEquals(first.isPresent(), second.isPresent());
            var reservation = first.orElseGet(second::orElseThrow);
            reservation.close();
            reservation.close();
            assertEquals(60, headroom.snapshot().backgroundAvailable());
        }
    }

    @Test
    void concurrentBackgroundReservationsLeaveARequiredSlotAvailable() throws Exception {
        var headroom = new RecoveryHeadroom(new RecoveryHeadroom.Limits(10, 30, 2, 1),
                () -> new RecoveryHeadroom.Space(100, 100));
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { start.await(); return headroom.reserve(BACKGROUND, 1); });
            var b = pool.submit(() -> { start.await(); return headroom.reserve(BACKGROUND, 1); });
            start.countDown();
            var first = a.get(5, TimeUnit.SECONDS);
            var second = b.get(5, TimeUnit.SECONDS);
            assertNotEquals(first.isPresent(), second.isPresent());
            try (var optional = first.orElseGet(second::orElseThrow);
                 var required = headroom.reserve(REQUIRED, 30).orElseThrow()) {
                assertEquals(2, headroom.snapshot().reservations());
                assertEquals(1, optional.bytes());
                assertEquals(30, required.bytes());
                assertEquals(Optional.empty(), headroom.reserve(REQUIRED, 1));
                optional.close();
                optional.close();
                try (var optionalRetry = headroom.reserve(BACKGROUND, 1).orElseThrow()) {
                    assertEquals(2, headroom.snapshot().reservations());
                }
            }
        }
        try (var first = headroom.reserve(REQUIRED, 30).orElseThrow();
             var second = headroom.reserve(REQUIRED, 30).orElseThrow()) {
            assertEquals(2, headroom.snapshot().reservations());
        }
    }

    @Test
    void anEntirelyReservedSlotLimitRefusesOptionalWorkWithoutTakingTheRecoverySlot() throws IOException {
        var headroom = new RecoveryHeadroom(new RecoveryHeadroom.Limits(0, 0, 1, 1),
                () -> new RecoveryHeadroom.Space(100, 100));
        assertEquals(Optional.empty(), headroom.reserve(BACKGROUND, 1));
        try (var required = headroom.reserve(REQUIRED, 100).orElseThrow()) {
            assertEquals(100, required.bytes());
        }
        assertThrows(IllegalArgumentException.class, () -> new RecoveryHeadroom.Limits(0, 0, 1, 2));
        assertThrows(IllegalArgumentException.class, () -> new RecoveryHeadroom.Limits(0, 0, 1, -1));
    }

    @Test
    void obtainsActualFilesystemSpaceAndFailsClosedWhenSpaceCannotBeObserved() throws IOException {
        var real = new RecoveryHeadroom(temp.toRealPath(), new RecoveryHeadroom.Limits(0, 0, 1));
        assertTrue(real.snapshot().filesystem().totalBytes() > 0);
        var unavailable = new RecoveryHeadroom(temp.resolve("missing"), new RecoveryHeadroom.Limits(0, 0, 1));
        assertThrows(IOException.class, () -> unavailable.reserve(REQUIRED, 1));
    }
}
