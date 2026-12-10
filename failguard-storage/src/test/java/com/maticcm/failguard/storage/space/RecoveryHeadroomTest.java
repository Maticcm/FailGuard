package com.maticcm.failguard.storage.space;

import static com.maticcm.failguard.storage.space.RecoveryHeadroom.Work.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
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
    void obtainsActualFilesystemSpaceAndFailsClosedWhenSpaceCannotBeObserved() throws IOException {
        var real = new RecoveryHeadroom(temp, new RecoveryHeadroom.Limits(0, 0, 1));
        assertTrue(real.snapshot().filesystem().totalBytes() > 0);
        var unavailable = new RecoveryHeadroom(temp.resolve("missing"), new RecoveryHeadroom.Limits(0, 0, 1));
        assertThrows(IOException.class, () -> unavailable.reserve(REQUIRED, 1));
    }
}
