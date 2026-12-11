package com.maticcm.failguard.storage.sync;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Bounded background executor for private snapshot observations. */
public final class SnapshotHashWorker implements AutoCloseable {
    private final ThreadPoolExecutor executor;
    private final Duration shutdownTimeout;
    private final long maxFileBytes;
    private final Observer observer;
    private final Set<FutureTask<StableFileHash.Observation>> outstanding = ConcurrentHashMap.newKeySet();

    public SnapshotHashWorker(int workers, int queueSize, long maxFileBytes, Duration shutdownTimeout) {
        this(workers, queueSize, maxFileBytes, shutdownTimeout, StableFileHash::observe);
    }

    SnapshotHashWorker(int workers, int queueSize, long maxFileBytes, Duration shutdownTimeout, Observer observer) {
        if (workers < 1 || workers > 16 || queueSize < 1 || queueSize > 1024 || maxFileBytes < 0
                || shutdownTimeout.isNegative() || shutdownTimeout.isZero()
                || shutdownTimeout.compareTo(Duration.ofMinutes(1)) > 0) {
            throw new IllegalArgumentException("Invalid snapshot hash worker limits");
        }
        this.shutdownTimeout = shutdownTimeout;
        this.maxFileBytes = maxFileBytes;
        this.observer = Objects.requireNonNull(observer);
        var ids = new AtomicInteger();
        this.executor = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueSize), task -> {
                    var thread = new Thread(task, "failguard-snapshot-hash-" + ids.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                });
    }

    /** Enqueue without filesystem access. Saturation is reported immediately to the caller. */
    public Future<StableFileHash.Observation> submit(Path privateSnapshot, ArtifactPath path) {
        Objects.requireNonNull(privateSnapshot);
        Objects.requireNonNull(path);
        var request = new FutureTask<StableFileHash.Observation>(
                () -> observer.observe(privateSnapshot, path, maxFileBytes)) {
            @Override
            protected void done() {
                outstanding.remove(this);
                if (isCancelled()) {
                    executor.remove(this);
                }
            }
        };
        outstanding.add(request);
        try {
            executor.execute(request);
        } catch (RejectedExecutionException rejected) {
            request.cancel(false);
            throw rejected;
        }
        return request;
    }

    @Override
    public void close() throws IOException {
        executor.shutdownNow();
        outstanding.forEach(task -> task.cancel(true));
        try {
            if (!executor.awaitTermination(shutdownTimeout.toNanos(), TimeUnit.NANOSECONDS)) {
                throw new IOException("Snapshot hash workers did not stop within the shutdown deadline");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Snapshot hash shutdown interrupted");
        }
    }

    @FunctionalInterface
    interface Observer {
        StableFileHash.Observation observe(Path root, ArtifactPath path, long maxBytes) throws IOException;
    }
}
