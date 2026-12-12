package com.maticcm.failguard.storage.reconcile;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Bounded, worker-owned watch polling. Periodic scans remain necessary for missed notifications. */
public final class DirectoryWatchHints implements AutoCloseable {
    private final Path root;
    private final int maxDepth;
    private final int maxDirectories;
    private final int maxScanEntries;
    private final long intervalNanos;
    private final DirtyReconciliation queue;
    private final WatchService watcher;
    private final Map<Path, WatchKey> registered = new HashMap<>();
    private WatchKey pendingKey;
    private boolean refreshRequired;
    private long lastPeriodic;

    public DirectoryWatchHints(Path directory, int maxDepth, int maxDirectories, int maxScanEntries,
                               Duration interval,
                               DirtyReconciliation queue) throws IOException {
        this.root = directory.toAbsolutePath().normalize();
        if (maxDepth < 0 || maxDepth > 128 || maxDirectories < 1 || maxScanEntries < maxDirectories
                || interval.isNegative()
                || interval.isZero() || interval.compareTo(Duration.ofDays(1)) > 0) {
            throw new IllegalArgumentException("Invalid reconciliation watch limits");
        }
        this.maxDepth = maxDepth;
        this.maxDirectories = maxDirectories;
        this.maxScanEntries = maxScanEntries;
        this.intervalNanos = interval.toNanos();
        this.queue = Objects.requireNonNull(queue);
        if (queue.stateDirectory().startsWith(root)) {
            throw new IllegalArgumentException("Reconciliation state must be outside the watched directory");
        }
        this.watcher = root.getFileSystem().newWatchService();
        try {
            refresh();
            this.lastPeriodic = System.nanoTime();
        } catch (IOException | RuntimeException failure) {
            watcher.close();
            throw failure;
        }
    }

    /** Poll bounded work on a worker. Call frequently enough to meet reconciliation deadlines. */
    public void poll(int maxKeys, int maxEvents) throws IOException {
        if (maxKeys < 1 || maxEvents < 1) {
            throw new IllegalArgumentException("Invalid reconciliation polling limits");
        }
        long now = System.nanoTime();
        if (now - lastPeriodic >= intervalNanos) {
            queue.request(DirtyReconciliation.Reason.PERIODIC);
            lastPeriodic = now;
            refreshRequired = true;
        }
        int remaining = maxEvents;
        for (int keys = 0; keys < maxKeys; keys++) {
            if (pendingKey == null) {
                pendingKey = watcher.poll();
            }
            if (pendingKey == null) {
                break;
            }
            // A dequeued key stays signalled until reset. Keep it if the durable request fails.
            queue.request(DirtyReconciliation.Reason.WATCH_EVENT);
            WatchKey key = pendingKey;
            for (var event : key.pollEvents()) {
                if (remaining == 0 || event.kind() == StandardWatchEventKinds.OVERFLOW) {
                    refreshRequired = true;
                    queue.request(DirtyReconciliation.Reason.WATCH_OVERFLOW);
                    break;
                }
                remaining--;
                if (event.kind() == StandardWatchEventKinds.ENTRY_CREATE
                        && key.watchable() instanceof Path directory && event.context() instanceof Path child
                        && Files.isDirectory(directory.resolve(child), LinkOption.NOFOLLOW_LINKS)) {
                    refreshRequired = true;
                }
            }
            if (!key.reset()) {
                if (key.watchable() instanceof Path directory) {
                    registered.remove(directory, key);
                }
                refreshRequired = true;
                queue.request(DirtyReconciliation.Reason.WATCH_COVERAGE_LOST);
            }
            pendingKey = null;
            if (remaining == 0) {
                break;
            }
        }
        if (refreshRequired) {
            refresh();
            refreshRequired = false;
        }
    }

    private void refresh() throws IOException {
        var next = new HashMap<Path, WatchKey>();
        try {
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !root.equals(root.toRealPath())) {
                queue.request(DirtyReconciliation.Reason.WATCH_COVERAGE_LOST);
                return;
            }
            Files.walkFileTree(root, Set.of(), maxDepth + 1, new SimpleFileVisitor<>() {
                private int visited;

                private boolean withinBudget() throws IOException {
                    if (++visited <= maxScanEntries) {
                        return true;
                    }
                    queue.request(DirtyReconciliation.Reason.WATCH_COVERAGE_LOST);
                    return false;
                }

                @Override
                public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                    if (!withinBudget() || next.size() == maxDirectories) {
                        queue.request(DirtyReconciliation.Reason.WATCH_COVERAGE_LOST);
                        return FileVisitResult.TERMINATE;
                    }
                    if (!directory.equals(directory.toRealPath())) {
                        queue.request(DirtyReconciliation.Reason.WATCH_COVERAGE_LOST);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    try {
                        WatchKey key = directory.register(watcher, StandardWatchEventKinds.ENTRY_CREATE,
                                StandardWatchEventKinds.ENTRY_MODIFY, StandardWatchEventKinds.ENTRY_DELETE);
                        next.put(directory, key);
                    } catch (IOException unavailable) {
                        queue.request(DirtyReconciliation.Reason.WATCH_COVERAGE_LOST);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    if (attributes.isDirectory()) {
                        queue.request(DirtyReconciliation.Reason.WATCH_COVERAGE_LOST);
                    }
                    return withinBudget() ? FileVisitResult.CONTINUE : FileVisitResult.TERMINATE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException error) throws IOException {
                    queue.request(DirtyReconciliation.Reason.WATCH_COVERAGE_LOST);
                    return withinBudget() ? FileVisitResult.CONTINUE : FileVisitResult.TERMINATE;
                }
            });
        } finally {
            Set<WatchKey> retained = Set.copyOf(next.values());
            for (WatchKey key : registered.values()) {
                if (!retained.contains(key)) {
                    key.cancel();
                }
            }
            registered.clear();
            registered.putAll(next);
        }
    }

    @Override
    public void close() throws IOException {
        watcher.close();
    }
}
