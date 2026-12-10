package com.maticcm.failguard.storage.sync;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SnapshotHashWorkerTest {
    @TempDir Path temp;

    @Test
    void observesContentOnTheWorkerAndAppliesTheFileSizeLimit() throws Exception {
        var path = new ArtifactPath("file.bin");
        Files.writeString(temp.resolve(path.value()), "abc");
        try (var worker = new SnapshotHashWorker(2, 1, 3, Duration.ofSeconds(5))) {
            var result = worker.submit(temp, path).get(5, TimeUnit.SECONDS);
            assertEquals(3, result.size());
            assertEquals("6437b3ac38465133ffb63b75273a8db548c558465d79db03fd359c6cd5bd9d85", result.digest());
            Files.writeString(temp.resolve(path.value()), "four");
            assertThrows(ExecutionException.class, () -> worker.submit(temp, path).get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void boundsAdmissionAndCancellationReleasesQueueCapacity() throws Exception {
        var active = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var worker = new SnapshotHashWorker(1, 1, 3, Duration.ofSeconds(5), (root, path, bytes) -> {
            active.countDown();
            try {
                new CountDownLatch(1).await();
                throw new AssertionError("Worker fixture must be cancelled");
            } catch (InterruptedException cancelled) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Fixture observed cancellation");
            }
        });
        var path = new ArtifactPath("file.bin");
        try {
            var first = worker.submit(temp, path);
            assertTrue(active.await(5, TimeUnit.SECONDS));
            var pending = worker.submit(temp, path);
            assertThrows(RejectedExecutionException.class, () -> worker.submit(temp, path));
            assertTrue(pending.cancel(false));
            var next = worker.submit(temp, path);
            assertTrue(first.cancel(true));
            assertTrue(interrupted.await(5, TimeUnit.SECONDS));
            worker.close();
            assertTrue(first.isCancelled());
            assertTrue(pending.isCancelled());
            assertTrue(next.isDone());
            assertThrows(RejectedExecutionException.class, () -> worker.submit(temp, path));
        } finally {
            worker.close();
        }
    }
}
