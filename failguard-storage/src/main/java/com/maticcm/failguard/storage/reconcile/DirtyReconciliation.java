package com.maticcm.failguard.storage.reconcile;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;

/** Coalesces reconciliation requests under a persistent dirty marker and exclusive local custody. */
public final class DirtyReconciliation implements AutoCloseable {
    public enum Reason {
        STARTUP, RESTART_PENDING, WATCH_EVENT, WATCH_OVERFLOW, WATCH_COVERAGE_LOST, PERIODIC
    }

    public record Work(Set<Reason> reasons) {
        public Work {
            reasons = Set.copyOf(reasons);
        }
    }

    private final Path marker;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private final EnumSet<Reason> pending = EnumSet.noneOf(Reason.class);
    private Work current;

    private DirtyReconciliation(Path root, FileChannel lockChannel, FileLock lock) {
        this.marker = root.resolve("reconcile.dirty");
        this.lockChannel = lockChannel;
        this.lock = lock;
    }

    public static DirtyReconciliation open(Path stateDirectory) throws IOException {
        Path root = stateDirectory.toAbsolutePath().normalize();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !root.equals(root.toRealPath())) {
            throw new IOException("Reconciliation state directory is invalid");
        }
        Path lockPath = root.resolve("reconcile.lock");
        if (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
            requireEmptyFile(lockPath);
        }
        FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) {
                throw new IOException("Reconciliation already has a local owner");
            }
            var queue = new DirtyReconciliation(root, channel, lock);
            if (Files.exists(queue.marker, LinkOption.NOFOLLOW_LINKS)) {
                queue.request(Reason.RESTART_PENDING);
            }
            queue.request(Reason.STARTUP);
            return queue;
        } catch (OverlappingFileLockException conflict) {
            channel.close();
            throw new IOException("Reconciliation already has a local owner");
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }

    public synchronized void request(Reason reason) throws IOException {
        requireOpen();
        if (current == null && pending.isEmpty()) {
            if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
                requireEmptyFile(marker);
            } else {
                Files.createFile(marker);
            }
            try (FileChannel dirty = FileChannel.open(marker, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                dirty.force(true);
            }
        }
        pending.add(reason);
    }

    public synchronized Optional<Work> claim() throws IOException {
        requireOpen();
        if (current != null || pending.isEmpty()) {
            return Optional.empty();
        }
        current = new Work(pending);
        pending.clear();
        return Optional.of(current);
    }

    /** Mark success after publishing the reconciled result and its revisions. */
    public synchronized void complete(Work work, boolean succeeded) throws IOException {
        requireOpen();
        if (current == null || current != work) {
            throw new IllegalArgumentException("Work is not the active reconciliation claim");
        }
        if (!succeeded) {
            pending.addAll(work.reasons());
        }
        if (pending.isEmpty()) {
            Files.delete(marker);
        }
        current = null;
    }

    @Override
    public synchronized void close() throws IOException {
        try {
            if (lock.isValid()) {
                lock.release();
            }
        } finally {
            lockChannel.close();
        }
    }

    Path stateDirectory() {
        return marker.getParent();
    }

    private void requireOpen() throws IOException {
        if (!lock.isValid()) {
            throw new IOException("Reconciliation is closed");
        }
    }

    private static void requireEmptyFile(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.equals(file.toRealPath())
                || Files.size(file) != 0) {
            throw new IOException("Reconciliation state entry is invalid");
        }
    }
}
