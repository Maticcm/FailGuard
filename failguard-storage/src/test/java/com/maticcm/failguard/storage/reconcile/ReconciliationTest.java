package com.maticcm.failguard.storage.reconcile;

import static com.maticcm.failguard.storage.reconcile.DirtyReconciliation.Reason.*;
import static org.junit.jupiter.api.Assertions.*;

import com.maticcm.failguard.storage.fs.LockProbe;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReconciliationTest {
    @TempDir Path temp;

    @Test
    void rejectedSameJvmOpenPreservesCustodyAgainstAnIndependentProcess() throws Exception {
        try (var owner = DirtyReconciliation.open(temp)) {
            assertThrows(IOException.class, () -> DirtyReconciliation.open(temp));
            var probe = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", location(LockProbe.class), LockProbe.class.getName(),
                    temp.resolve("reconcile.lock").toString()).redirectErrorStream(true).start();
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
    void aCompletedScanCannotClearNewWorkAndFailedScansRetry() throws IOException {
        try (var queue = DirtyReconciliation.open(temp)) {
            var initial = queue.claim().orElseThrow();
            assertEquals(Set.of(STARTUP), initial.reasons());
            queue.request(WATCH_EVENT);
            queue.request(WATCH_EVENT);
            queue.request(WATCH_OVERFLOW);
            queue.complete(initial, true);
            assertTrue(Files.exists(temp.resolve("reconcile.dirty")));
            var next = queue.claim().orElseThrow();
            assertEquals(Set.of(WATCH_EVENT, WATCH_OVERFLOW), next.reasons());
            assertThrows(IllegalArgumentException.class, () -> queue.complete(initial, true));
            queue.complete(next, false);
            var retry = queue.claim().orElseThrow();
            assertEquals(next.reasons(), retry.reasons());
            queue.complete(retry, true);
            assertFalse(Files.exists(temp.resolve("reconcile.dirty")));
            assertTrue(queue.claim().isEmpty());
        }
        try (var queue = DirtyReconciliation.open(temp)) {
            assertEquals(Set.of(STARTUP), queue.claim().orElseThrow().reasons());
        }
    }

    @Test
    void restartFindsAnUnfinishedScanAfterAbruptProcessDeath() throws Exception {
        String classpath = String.join(java.io.File.pathSeparator,
                location(ReconciliationCrashWorker.class), location(DirtyReconciliation.class));
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, ReconciliationCrashWorker.class.getName(), temp.toString())
                .redirectErrorStream(true).start();
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(15), () ->
                    assertEquals("BARRIER", process.inputReader().readLine()));
            assertThrows(IOException.class, () -> DirtyReconciliation.open(temp));
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        }
        try (var queue = DirtyReconciliation.open(temp)) {
            var work = queue.claim().orElseThrow();
            assertEquals(Set.of(STARTUP, RESTART_PENDING), work.reasons());
            queue.complete(work, true);
        }
        assertFalse(Files.exists(temp.resolve("reconcile.dirty")));
    }

    @Test
    void observesNewDirectoriesAtomicReplaceAndDeletion() throws Exception {
        Path server = Files.createDirectory(temp.resolve("server"));
        Path state = Files.createDirectory(temp.resolve("state"));
        try (var queue = DirtyReconciliation.open(state);
                var hints = new DirectoryWatchHints(server, 4, 32, 100, Duration.ofMinutes(5), queue)) {
            consume(queue);
            Path plugins = Files.createDirectory(server.resolve("plugins"));
            assertTrue(waitForHints(hints, queue).contains(WATCH_EVENT));
            Path file = Files.writeString(plugins.resolve("plugin.jar"), "first");
            assertTrue(waitForHints(hints, queue).contains(WATCH_EVENT));
            Path replacement = Files.writeString(temp.resolve("replacement"), "replacement");
            Files.move(replacement, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            assertTrue(waitForHints(hints, queue).contains(WATCH_EVENT));
            Files.delete(file);
            assertTrue(waitForHints(hints, queue).contains(WATCH_EVENT));
        }
    }

    @Test
    void retriesTheSignalledKeyAfterDirtyMarkerWriteFailure() throws Exception {
        Path server = Files.createDirectory(temp.resolve("server"));
        Path state = Files.createDirectory(temp.resolve("state"));
        Path marker = state.resolve("reconcile.dirty");
        try (var queue = DirtyReconciliation.open(state);
                var hints = new DirectoryWatchHints(server, 4, 32, 100, Duration.ofMinutes(5), queue)) {
            consume(queue);
            // A nonempty marker makes request fail before it queues the first dirty scan.
            Files.writeString(marker, "invalid");
            Files.createDirectory(server.resolve("plugins"));
            long start = System.nanoTime();
            IOException failure = null;
            while (failure == null && System.nanoTime() - start < Duration.ofSeconds(5).toNanos()) {
                try {
                    hints.poll(32, 100);
                    Thread.sleep(10);
                } catch (IOException expected) {
                    failure = expected;
                }
            }
            assertNotNull(failure, "Expected the watch event to reach the dirty queue");
            assertEquals("Reconciliation state entry is invalid", failure.getMessage());
            assertTrue(queue.claim().isEmpty());

            Files.delete(marker);
            // No new file changes or periodic trigger are needed to retry the signalled key.
            hints.poll(32, 100);
            assertTrue(Files.isRegularFile(marker));
            assertTrue(consume(queue).contains(WATCH_EVENT));

            Files.writeString(server.resolve("plugins/plugin.jar"), "new content");
            assertTrue(waitForHints(hints, queue).contains(WATCH_EVENT));
        }
    }

    @Test
    void periodicRefreshReportsCoverageLimitsAndRequestsAFullScan() throws IOException {
        Path server = Files.createDirectory(temp.resolve("server"));
        Path state = Files.createDirectory(temp.resolve("state"));
        Files.createDirectory(server.resolve("plugins"));
        try (var queue = DirtyReconciliation.open(state);
                var hints = new DirectoryWatchHints(server, 4, 1, 1, Duration.ofNanos(1), queue)) {
            assertTrue(consume(queue).contains(WATCH_COVERAGE_LOST));
            hints.poll(1, 1);
            assertEquals(Set.of(PERIODIC, WATCH_COVERAGE_LOST), consume(queue));
        }
    }

    private static Set<DirtyReconciliation.Reason> waitForHints(DirectoryWatchHints hints,
                                                               DirtyReconciliation queue) throws Exception {
        long start = System.nanoTime();
        do {
            hints.poll(32, 100);
            var work = queue.claim();
            if (work.isPresent()) {
                queue.complete(work.get(), true);
                return work.get().reasons();
            }
            Thread.sleep(10);
        } while (System.nanoTime() - start < Duration.ofSeconds(5).toNanos());
        throw new AssertionError("Expected filesystem watcher event");
    }

    private static Set<DirtyReconciliation.Reason> consume(DirtyReconciliation queue) throws IOException {
        var work = queue.claim().orElseThrow();
        queue.complete(work, true);
        return work.reasons();
    }

    private static String location(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }
}
