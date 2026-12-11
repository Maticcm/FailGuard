package com.maticcm.failguard.storage.fs;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Exclusive local custody of a stable lock file in a private, operator-controlled directory. */
public final class LocalCustody implements AutoCloseable {
    private static final Set<Path> RESERVED = ConcurrentHashMap.newKeySet();

    private final Path path;
    private final FileChannel channel;
    private final FileLock lock;
    private boolean closed;

    public static final class Busy extends IOException {
        private Busy(Throwable cause) {
            super("Storage directory already has a local owner", cause);
        }
    }

    private LocalCustody(Path path, FileChannel channel, FileLock lock) {
        this.path = path;
        this.channel = channel;
        this.lock = lock;
    }

    public static LocalCustody acquire(Path file) throws IOException {
        var absolute = file.toAbsolutePath().normalize();
        var parent = absolute.getParent();
        if (parent == null || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)
                || !parent.equals(parent.toRealPath())) {
            throw new IOException("Invalid custody directory");
        }
        var path = parent.toRealPath().resolve(absolute.getFileName());
        // On POSIX, closing a second descriptor for this file can drop the process's existing lock.
        if (!RESERVED.add(path)) {
            throw new Busy(null);
        }
        FileChannel channel = null;
        try {
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                    && (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    || !path.equals(path.toRealPath()) || Files.size(path) != 0)) {
                throw new IOException("Invalid custody entry");
            }
            channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS);
            FileLock lock = channel.tryLock();
            if (lock == null) {
                throw new Busy(null);
            }
            return new LocalCustody(path, channel, lock);
        } catch (IOException | RuntimeException | Error failure) {
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            RESERVED.remove(path);
            if (failure instanceof OverlappingFileLockException) {
                throw new Busy(failure);
            }
            throw failure;
        }
    }

    public synchronized boolean isValid() {
        return !closed && lock.isValid();
    }

    @Override
    public synchronized void close() throws IOException {
        if (!closed) {
            try {
                channel.close();
            } finally {
                closed = true;
                RESERVED.remove(path);
            }
        }
    }
}
