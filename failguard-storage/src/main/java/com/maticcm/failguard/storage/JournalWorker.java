package com.maticcm.failguard.storage;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Nonblocking admission. Open the journal on an I/O thread before transferring ownership here. */
public final class JournalWorker {
    private final TickJournal journal;
    private final CompletableFuture<Void> closed = new CompletableFuture<>();
    private final ThreadPoolExecutor executor;

    public JournalWorker(TickJournal journal, int queuedOperations) {
        this.journal = Objects.requireNonNull(journal);
        if (queuedOperations < 1 || queuedOperations > 32) {
            throw new IllegalArgumentException("Expected 1 to 32 queued operations");
        }
        executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queuedOperations), work -> new Thread(work, "failguard-journal")) {
            @Override
            protected void terminated() {
                try {
                    JournalWorker.this.journal.close();
                    closed.complete(null);
                } catch (Exception failure) {
                    closed.completeExceptionally(failure);
                }
            }
        };
    }

    public CompletionStage<TickJournal.State> prepare(TickMutation mutation) {
        return submit(() -> journal.prepare(mutation));
    }

    public CompletionStage<Void> adoptEpoch(long epoch) {
        return submit(() -> {
            journal.adoptEpoch(epoch);
            return null;
        });
    }

    public CompletionStage<Void> recordDecision(long epoch, UUID operation, TickJournal.State state) {
        return submit(() -> {
            journal.recordDecision(epoch, operation, state);
            return null;
        });
    }

    /** Stops admission and drains accepted operations. Completion runs on the closing thread. */
    public CompletionStage<Void> closeAsync() {
        executor.shutdown();
        return closed.minimalCompletionStage();
    }

    private <T> CompletionStage<T> submit(java.util.concurrent.Callable<T> operation) {
        var result = new CompletableFuture<T>();
        try {
            executor.execute(() -> {
                try {
                    result.complete(operation.call());
                } catch (Exception failure) {
                    result.completeExceptionally(failure);
                }
            });
        } catch (RejectedExecutionException failure) {
            result.completeExceptionally(failure);
        }
        return result.minimalCompletionStage();
    }
}
