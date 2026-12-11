package com.maticcm.failguard.storage.space;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

/** Local admission accounting for one cooperative storage worker group and filesystem. */
public final class RecoveryHeadroom {
    public enum Work { BACKGROUND, REQUIRED }

    public record Limits(long safetyFloor, long recoveryReserve, int maxReservations, int requiredReservations) {
        public Limits(long safetyFloor, long recoveryReserve, int maxReservations) {
            this(safetyFloor, recoveryReserve, maxReservations, 0);
        }

        public Limits {
            if (safetyFloor < 0 || recoveryReserve < 0 || recoveryReserve > Long.MAX_VALUE - safetyFloor
                    || maxReservations < 1 || maxReservations > 16_384
                    || requiredReservations < 0 || requiredReservations > maxReservations) {
                throw new IllegalArgumentException("Invalid storage reservation limits");
            }
        }
    }

    public record Space(long totalBytes, long usableBytes) {
        public Space {
            if (totalBytes < 0 || usableBytes < 0 || usableBytes > totalBytes) {
                throw new IllegalArgumentException("Invalid filesystem space observation");
            }
        }
    }

    public record Snapshot(Space filesystem, int reservations, long backgroundReserved, long requiredReserved,
                           long backgroundAvailable, long requiredAvailable) {
    }

    public final class Reservation implements AutoCloseable {
        private final Work work;
        private final long bytes;
        private long allocated;
        private boolean open = true;

        private Reservation(Work work, long bytes) {
            this.work = work;
            this.bytes = bytes;
        }

        public long bytes() {
            return bytes;
        }

        /**
         * Report cumulative physical allocation already charged to this filesystem's usable space.
         * Report only this reservation's writes, after their allocation is visible to the space probe.
         */
        public void recordAllocated(long totalBytes) {
            synchronized (RecoveryHeadroom.this) {
                if (!open) {
                    throw new IllegalStateException("Storage reservation is closed");
                }
                if (totalBytes < allocated || totalBytes > bytes) {
                    throw new IllegalArgumentException("Invalid cumulative storage allocation");
                }
                release(totalBytes - allocated);
                allocated = totalBytes;
            }
        }

        @Override
        public void close() {
            synchronized (RecoveryHeadroom.this) {
                if (!open) {
                    return;
                }
                open = false;
                active--;
                if (work == Work.BACKGROUND) {
                    backgroundActive--;
                }
                release(bytes - allocated);
            }
        }

        private void release(long remaining) {
            if (work == Work.BACKGROUND) {
                background -= remaining;
            } else {
                required -= remaining;
            }
        }
    }

    private final Limits limits;
    private final Probe probe;
    private int active;
    private int backgroundActive;
    private long background;
    private long required;

    public RecoveryHeadroom(Path root, Limits limits) {
        this(limits, filesystem(root));
    }

    RecoveryHeadroom(Limits limits, Probe probe) {
        this.limits = Objects.requireNonNull(limits);
        this.probe = Objects.requireNonNull(probe);
    }

    /** The caller supplies authoritative work classification and holds the reservation through the write. */
    public synchronized Optional<Reservation> reserve(Work work, long bytes) throws IOException {
        Objects.requireNonNull(work);
        if (bytes < 1) {
            throw new IllegalArgumentException("A storage reservation must be positive");
        }
        if (active == limits.maxReservations() || (work == Work.BACKGROUND
                && backgroundActive == limits.maxReservations() - limits.requiredReservations())) {
            return Optional.empty();
        }
        var snapshot = snapshot();
        long available = work == Work.BACKGROUND ? snapshot.backgroundAvailable() : snapshot.requiredAvailable();
        if (bytes > available) {
            return Optional.empty();
        }
        if (work == Work.BACKGROUND) {
            backgroundActive++;
            background += bytes;
        } else {
            required += bytes;
        }
        active++;
        return Optional.of(new Reservation(work, bytes));
    }

    public synchronized Snapshot snapshot() throws IOException {
        Space observed = probe.read();
        long remainder = subtractAvailable(observed.usableBytes(), background);
        remainder = subtractAvailable(remainder, required);
        long mandatory = subtractAvailable(remainder, limits.safetyFloor());
        long optional = subtractAvailable(mandatory, limits.recoveryReserve());
        return new Snapshot(observed, active, background, required, optional, mandatory);
    }

    private static long subtractAvailable(long available, long charge) {
        return available > charge ? available - charge : 0;
    }

    private static Probe filesystem(Path root) {
        Path directory = root.toAbsolutePath().normalize();
        return () -> {
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || !directory.equals(directory.toRealPath())) {
                throw new IOException("Storage reservation root is not a real directory");
            }
            var store = Files.getFileStore(directory);
            return new Space(store.getTotalSpace(), store.getUsableSpace());
        };
    }

    @FunctionalInterface
    interface Probe {
        Space read() throws IOException;
    }
}
