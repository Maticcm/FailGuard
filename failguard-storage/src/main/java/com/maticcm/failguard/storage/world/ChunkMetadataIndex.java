package com.maticcm.failguard.storage.world;

import com.maticcm.failguard.storage.MutationCodec;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/** Derived chunk observations in one checksummed, bounded file per region. */
public final class ChunkMetadataIndex implements AutoCloseable {
    private static final int MAGIC = 0x46474349;
    private static final int VERSION = 1;
    private static final int SIDE = 32;
    private static final int SLOTS = SIDE * SIDE;
    private static final int DIGEST_BYTES = 32;
    private static final int HEADER_BYTES = Integer.BYTES * 3 + DIGEST_BYTES;
    private static final int RECORD_BYTES = Short.BYTES + 1 + Integer.BYTES * 2 + Long.BYTES * 5 + DIGEST_BYTES;
    private static final int MAX_FILE_BYTES = HEADER_BYTES + SLOTS * RECORD_BYTES + DIGEST_BYTES;
    private static final HexFormat HEX = HexFormat.of();
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    public record Region(UUID world, String dimension, int x, int z) {
        public Region {
            new ChunkPriority.Key(world, dimension, Math.multiplyExact(x, SIDE), Math.multiplyExact(z, SIDE));
        }

        static Region of(ChunkPriority.Key key) {
            return new Region(key.world(), key.dimension(), Math.floorDiv(key.x(), SIDE), Math.floorDiv(key.z(), SIDE));
        }

        ChunkPriority.Key key(int slot) {
            return new ChunkPriority.Key(world, dimension, x * SIDE + slot % SIDE, z * SIDE + slot / SIDE);
        }

        String id() {
            byte[] name = dimension.getBytes(StandardCharsets.US_ASCII);
            var identity = ByteBuffer.allocate(Long.BYTES * 2 + Integer.BYTES * 3 + name.length);
            identity.putLong(world.getMostSignificantBits()).putLong(world.getLeastSignificantBits())
                    .putInt(name.length).put(name).putInt(x).putInt(z);
            return HEX.formatHex(MutationCodec.blake3(identity.array()));
        }
    }

    /** Derived observations carry no authoritative checkpoint state. */
    public record Observation(ChunkPriority.Key key, String observedDigest, int visits, int qualifyingVisits,
                              long totalVisitMillis, long longestVisitMillis, long modifiedMillis,
                              long lastSyncedMillis, long storedBytes, boolean modified, boolean protectedRegion,
                              boolean persistentAssets) {
        public Observation {
            if (key == null || !DIGEST.matcher(observedDigest).matches() || visits < 0 || qualifyingVisits < 0
                    || qualifyingVisits > visits || totalVisitMillis < 0 || longestVisitMillis < 0
                    || longestVisitMillis > totalVisitMillis || modifiedMillis < 0 || lastSyncedMillis < 0
                    || storedBytes < 0) {
                throw new IllegalArgumentException("Invalid chunk observation");
            }
        }
    }

    private final Path directory;
    private final FileChannel custody;
    private final FileLock lock;

    private ChunkMetadataIndex(Path directory, FileChannel custody, FileLock lock) {
        this.directory = directory;
        this.custody = custody;
        this.lock = lock;
    }

    public static ChunkMetadataIndex open(Path directory) throws IOException {
        Path root = directory.toAbsolutePath().normalize();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !root.equals(root.toRealPath())) {
            throw new IOException("Chunk index must use a real private directory");
        }
        Path lockPath = root.resolve("index.lock");
        if (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)
                && (!Files.isRegularFile(lockPath, LinkOption.NOFOLLOW_LINKS) || Files.size(lockPath) != 0)) {
            throw new IOException("Invalid chunk index lock entry");
        }
        FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) {
                throw new IOException("Chunk index already has a writer");
            }
            return new ChunkMetadataIndex(root, channel, lock);
        } catch (OverlappingFileLockException conflict) {
            channel.close();
            throw new IOException("Chunk index already has a writer");
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }

    /** Rebuilds the derived index for a region from a fresh complete observation set. */
    public synchronized void replace(Region region, List<Observation> observations) throws IOException {
        replace(region, observations, () -> {});
    }

    synchronized void replace(Region region, List<Observation> observations, Runnable beforePublish) throws IOException {
        requireOpen();
        write(region, mapRegion(region, observations), beforePublish);
    }

    /** Applies additions and observed removals to this index, without modifying an Anvil file. */
    public synchronized void update(Region region, List<Observation> observations, Set<ChunkPriority.Key> removals)
            throws IOException {
        requireOpen();
        if (removals.size() > SLOTS) {
            throw new IllegalArgumentException("Too many region index removals");
        }
        var changes = mapRegion(region, observations);
        var entries = read(region);
        for (ChunkPriority.Key key : removals) {
            int slot = slot(region, key);
            if (changes.containsKey(slot)) {
                throw new IllegalArgumentException("Conflicting region observation change");
            }
            entries.remove(slot);
        }
        entries.putAll(changes);
        write(region, entries, () -> {});
    }

    public synchronized List<Observation> query(UUID world, String dimension, int minX, int minZ, int maxX, int maxZ,
                                                int maxRegions, int maxResults) throws IOException {
        requireOpen();
        if (minX > maxX || minZ > maxZ || maxRegions < 1 || maxRegions > 256 || maxResults < 0
                || maxResults > 16_384) {
            throw new IllegalArgumentException("Invalid chunk spatial query limits");
        }
        int firstX = Math.floorDiv(minX, SIDE);
        int lastX = Math.floorDiv(maxX, SIDE);
        int firstZ = Math.floorDiv(minZ, SIDE);
        int lastZ = Math.floorDiv(maxZ, SIDE);
        if ((lastX - firstX + 1L) * (lastZ - firstZ + 1L) > maxRegions) {
            throw new IOException("Chunk spatial query exceeds its region limit");
        }
        var results = new ArrayList<Observation>();
        for (int z = firstZ; z <= lastZ; z++) {
            for (int x = firstX; x <= lastX; x++) {
                for (Observation observation : read(new Region(world, dimension, x, z)).values()) {
                    var key = observation.key();
                    if (key.x() >= minX && key.x() <= maxX && key.z() >= minZ && key.z() <= maxZ) {
                        if (results.size() == maxResults) {
                            throw new IOException("Chunk spatial query exceeds its result limit");
                        }
                        results.add(observation);
                    }
                }
            }
        }
        return List.copyOf(results);
    }

    private TreeMap<Integer, Observation> read(Region region) throws IOException {
        String id = region.id();
        Path file = directory.resolve(id);
        var entries = new TreeMap<Integer, Observation>();
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return entries;
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.equals(file.toRealPath())) {
            throw new IOException("Invalid region index object");
        }
        byte[] raw;
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            raw = input.readNBytes(MAX_FILE_BYTES + 1);
        }
        if (raw.length < HEADER_BYTES + DIGEST_BYTES || raw.length > MAX_FILE_BYTES) {
            throw new IOException("Invalid region index size");
        }
        int end = raw.length - DIGEST_BYTES;
        byte[] body = Arrays.copyOf(raw, end);
        if (!MessageDigest.isEqual(Arrays.copyOfRange(raw, end, raw.length), MutationCodec.blake3(body))) {
            throw new IOException("Region index integrity check failed");
        }
        var input = ByteBuffer.wrap(body);
        if (input.getInt() != MAGIC || input.getInt() != VERSION || !id.equals(readDigest(input))) {
            throw new IOException("Region index identity or version mismatch");
        }
        int count = input.getInt();
        if (count < 0 || count > SLOTS || end != HEADER_BYTES + count * RECORD_BYTES) {
            throw new IOException("Region index record count does not match length");
        }
        int previous = -1;
        for (int i = 0; i < count; i++) {
            int slot = Short.toUnsignedInt(input.getShort());
            int flags = Byte.toUnsignedInt(input.get());
            if (slot <= previous || slot >= SLOTS || flags > 7) {
                throw new IOException("Invalid region index record");
            }
            try {
                entries.put(slot, new Observation(region.key(slot), readDigest(input), input.getInt(), input.getInt(),
                        input.getLong(), input.getLong(), input.getLong(), input.getLong(), input.getLong(),
                        (flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0));
            } catch (IllegalArgumentException invalid) {
                throw new IOException("Invalid stored chunk observation");
            }
            previous = slot;
        }
        return entries;
    }

    private void write(Region region, TreeMap<Integer, Observation> observations, Runnable beforePublish)
            throws IOException {
        String id = region.id();
        var body = ByteBuffer.allocate(HEADER_BYTES + observations.size() * RECORD_BYTES);
        body.putInt(MAGIC).putInt(VERSION).put(HEX.parseHex(id)).putInt(observations.size());
        observations.forEach((slot, observation) -> {
            int flags = (observation.modified() ? 1 : 0) | (observation.protectedRegion() ? 2 : 0)
                    | (observation.persistentAssets() ? 4 : 0);
            body.putShort(slot.shortValue()).put((byte) flags).put(HEX.parseHex(observation.observedDigest()))
                    .putInt(observation.visits()).putInt(observation.qualifyingVisits())
                    .putLong(observation.totalVisitMillis()).putLong(observation.longestVisitMillis())
                    .putLong(observation.modifiedMillis()).putLong(observation.lastSyncedMillis())
                    .putLong(observation.storedBytes());
        });
        ByteBuffer integrity = ByteBuffer.wrap(MutationCodec.blake3(body.array()));
        Path pending = directory.resolve(".index.part");
        Files.deleteIfExists(pending);
        try {
            try (var channel = FileChannel.open(pending, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                body.flip();
                while (body.hasRemaining()) {
                    channel.write(body);
                }
                while (integrity.hasRemaining()) {
                    channel.write(integrity);
                }
                channel.force(true);
            }
            beforePublish.run();
            requireOpen();
            Files.move(pending, directory.resolve(id), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private static String readDigest(ByteBuffer input) {
        byte[] raw = new byte[DIGEST_BYTES];
        input.get(raw);
        return HEX.formatHex(raw);
    }

    private static TreeMap<Integer, Observation> mapRegion(Region region, List<Observation> observations) {
        if (observations.size() > SLOTS) {
            throw new IllegalArgumentException("Too many region observations");
        }
        var mapped = new TreeMap<Integer, Observation>();
        for (Observation observation : observations) {
            if (mapped.put(slot(region, observation.key()), observation) != null) {
                throw new IllegalArgumentException("Duplicate chunk observation");
            }
        }
        return mapped;
    }

    private static int slot(Region region, ChunkPriority.Key key) {
        if (!Region.of(key).equals(region)) {
            throw new IllegalArgumentException("Chunk observation belongs to another region");
        }
        return Math.floorMod(key.z(), SIDE) * SIDE + Math.floorMod(key.x(), SIDE);
    }

    private void requireOpen() throws IOException {
        if (!lock.isValid()) {
            throw new IOException("Chunk index is closed");
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Chunk index interrupted");
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || !directory.equals(directory.toRealPath())) {
            throw new IOException("Chunk index directory changed");
        }
    }

    @Override
    public synchronized void close() throws IOException {
        try {
            if (lock.isValid()) {
                lock.release();
            }
        } finally {
            custody.close();
        }
    }
}
