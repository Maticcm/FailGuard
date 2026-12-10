package com.maticcm.failguard.storage.world;

import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** Structural observations from one offline Anvil file using the pinned Paper extent rules. */
public final class AnvilLayout {
    private static final int SECTOR_BYTES = 4096;
    private static final int HEADER_BYTES = 2 * SECTOR_BYTES;
    private static final int SIDE = 32;
    private static final int SLOTS = SIDE * SIDE;
    private static final int EXTERNAL_FLAG = 128;
    private static final int EXTENDED_EXTENT = 255;

    public enum Compression {
        GZIP, ZLIB, UNCOMPRESSED, LZ4
    }

    /** Offsets and lengths describe the stored layout. A sidecar is resolved beside the region file. */
    public record Chunk(int x, int z, long storedTimestampSeconds, int firstSector, int sectors,
                        Compression compression, long payloadBytes, String sidecar) {
    }

    public record Region(int x, int z, long size, List<Chunk> chunks) {
        public Region {
            chunks = List.copyOf(chunks);
        }
    }

    private record Extent(int slot, int first, int count) {
        int end() {
            return first + count;
        }
    }

    private AnvilLayout() {
    }

    public static Region read(Path directory, int regionX, int regionZ,
                              long maxRegionBytes, long maxSidecarBytes) throws IOException {
        int baseX = Math.multiplyExact(regionX, SIDE);
        int baseZ = Math.multiplyExact(regionZ, SIDE);
        if (maxRegionBytes < HEADER_BYTES || maxSidecarBytes < 1) {
            throw new IllegalArgumentException("Invalid Anvil read limits");
        }
        Path root = directory.toAbsolutePath().normalize();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !root.equals(root.toRealPath())) {
            throw new IOException("Anvil directory must be a real private directory");
        }
        Path region = root.resolve("r." + regionX + "." + regionZ + ".mca");
        BasicFileAttributes before = regularFile(region);
        long size = before.size();
        if (size < HEADER_BYTES || size > maxRegionBytes) {
            throw new IOException("Anvil region has an invalid or oversized length");
        }
        var chunks = new ArrayList<Chunk>();
        try (FileChannel file = FileChannel.open(region, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
            readFully(file, 0, header);
            ByteBuffer prefix = ByteBuffer.allocate(Integer.BYTES + 1);
            long fileSectors = Math.ceilDiv(size, SECTOR_BYTES);
            List<Extent> extents = extents(file, header, prefix, fileSectors);
            if (size % SECTOR_BYTES != 0 && extents.stream().noneMatch(extent -> extent.end() == fileSectors)) {
                throw new IOException("Anvil region has an unallocated partial trailing sector");
            }
            for (Extent extent : extents) {
                long offset = (long) extent.first() * SECTOR_BYTES;
                readFully(file, offset, prefix);
                int storedLength = prefix.getInt();
                int type = Byte.toUnsignedInt(prefix.get());
                if (storedLength < 1 || storedLength > (long) extent.count() * SECTOR_BYTES - Integer.BYTES) {
                    throw new IOException("Anvil chunk length exceeds its extent");
                }
                if (offset + Integer.BYTES + (long) storedLength > size) {
                    throw new EOFException("Anvil chunk payload extends beyond the physical file");
                }
                Compression compression = compression(type & ~EXTERNAL_FLAG);
                int x = baseX + extent.slot() % SIDE;
                int z = baseZ + extent.slot() / SIDE;
                String sidecar = null;
                long payloadBytes = storedLength - 1;
                if ((type & EXTERNAL_FLAG) != 0) {
                    if (payloadBytes != 0 || extent.count() != 1) {
                        throw new IOException("Anvil external chunk marker carries invalid inline data");
                    }
                    sidecar = "c." + x + "." + z + ".mcc";
                    payloadBytes = regularFile(root.resolve(sidecar)).size();
                    if (payloadBytes == 0 || payloadBytes > maxSidecarBytes) {
                        throw new IOException("Anvil external chunk size is invalid");
                    }
                } else if (payloadBytes == 0) {
                    throw new IOException("Anvil inline chunk has an empty payload");
                }
                int timestampOffset = SECTOR_BYTES + extent.slot() * Integer.BYTES;
                chunks.add(new Chunk(x, z, Integer.toUnsignedLong(header.getInt(timestampOffset)),
                        extent.first(), extent.count(), compression, payloadBytes, sidecar));
            }
            ByteBuffer repeated = ByteBuffer.allocate(HEADER_BYTES);
            readFully(file, 0, repeated);
            if (!header.equals(repeated) || file.size() != size) {
                throw new IOException("Anvil region layout changed during inspection");
            }
        }
        BasicFileAttributes after = regularFile(region);
        if (before.size() != after.size() || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !before.creationTime().equals(after.creationTime()) || !Objects.equals(before.fileKey(), after.fileKey())) {
            throw new IOException("Anvil region identity changed during inspection");
        }
        return new Region(regionX, regionZ, size, chunks);
    }

    private static List<Extent> extents(FileChannel file, ByteBuffer header, ByteBuffer prefix, long fileSectors)
            throws IOException {
        var extents = new ArrayList<Extent>();
        for (int slot = 0; slot < SLOTS; slot++) {
            int location = header.getInt(slot * Integer.BYTES);
            if (location == 0) {
                continue;
            }
            int first = location >>> 8;
            int count = location & 255;
            if (first < 2 || count == 0 || (long) first + count > fileSectors) {
                throw new IOException("Anvil sector location is outside its region");
            }
            if (count == EXTENDED_EXTENT) {
                // Pinned Paper uses the length prefix to recover the full extent for this sentinel.
                readFully(file, (long) first * SECTOR_BYTES, prefix);
                int storedLength = prefix.getInt();
                count = (int) Math.ceilDiv((long) storedLength + Integer.BYTES, SECTOR_BYTES);
                if (count < EXTENDED_EXTENT || (long) first + count > fileSectors) {
                    throw new IOException("Anvil extended sector location is outside its region");
                }
            }
            extents.add(new Extent(slot, first, count));
        }
        var sectors = new ArrayList<>(extents);
        sectors.sort(Comparator.comparingInt(Extent::first));
        int end = 2;
        for (Extent extent : sectors) {
            if (extent.first() < end) {
                throw new IOException("Anvil chunk extents overlap");
            }
            end = extent.end();
        }
        return extents;
    }

    private static Compression compression(int type) throws IOException {
        return switch (type) {
            case 1 -> Compression.GZIP;
            case 2 -> Compression.ZLIB;
            case 3 -> Compression.UNCOMPRESSED;
            case 4 -> Compression.LZ4;
            default -> throw new IOException("Unsupported Anvil chunk compression");
        };
    }

    private static BasicFileAttributes regularFile(Path file) throws IOException {
        var attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || !file.equals(file.toRealPath())) {
            throw new IOException("Anvil object is not a regular file in its region directory");
        }
        return attributes;
    }

    private static void readFully(FileChannel file, long position, ByteBuffer buffer) throws IOException {
        buffer.clear();
        while (buffer.hasRemaining()) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("Anvil inspection interrupted");
            }
            int read = file.read(buffer, position);
            if (read <= 0) {
                throw new EOFException("Incomplete Anvil metadata");
            }
            position += read;
        }
        buffer.flip();
    }
}
