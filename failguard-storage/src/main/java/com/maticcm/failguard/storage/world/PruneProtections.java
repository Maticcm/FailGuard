package com.maticcm.failguard.storage.world;

import com.maticcm.failguard.storage.MutationCodec;
import com.maticcm.failguard.storage.fs.LocalCustody;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/** Worker-side catalog of administrative prune exclusions, scoped to a world and dimension. */
public final class PruneProtections {
    private static final int MAGIC = 0x46475031;
    private static final int MAX_AREAS = 4096;
    private static final int MAX_BYTES = 1024 * 1024;
    private static final int HASH_BYTES = 32;
    private static final Pattern DIMENSION = Pattern.compile("[a-z0-9._-]{1,64}:[a-z0-9/._-]{1,128}");
    private final Path directory;

    public record Area(UUID id, UUID world, String dimension, int minX, int minZ, int maxX, int maxZ) {
        public Area {
            Objects.requireNonNull(id);
            Objects.requireNonNull(world);
            if (!DIMENSION.matcher(dimension).matches() || minX > maxX || minZ > maxZ) {
                throw new IllegalArgumentException("Invalid prune protection area");
            }
        }

        boolean contains(UUID targetWorld, String targetDimension, int x, int z) {
            return world.equals(targetWorld) && dimension.equals(targetDimension)
                    && x >= minX && x <= maxX && z >= minZ && z <= maxZ;
        }
    }

    public record Snapshot(long revision, List<Area> areas) {
        public Snapshot {
            if (revision < 1 || areas.size() > MAX_AREAS) {
                throw new IllegalArgumentException("Invalid prune protection snapshot");
            }
            var ordered = new TreeMap<UUID, Area>();
            for (Area area : areas) {
                if (ordered.put(area.id(), area) != null) {
                    throw new IllegalArgumentException("Duplicate prune protection area");
                }
            }
            areas = List.copyOf(ordered.values());
        }

        public PrunePreview.Safety protection(UUID world, String dimension, int x, int z) {
            Objects.requireNonNull(world);
            if (!DIMENSION.matcher(dimension).matches()) {
                throw new IllegalArgumentException("Invalid prune protection dimension");
            }
            return areas.stream().anyMatch(area -> area.contains(world, dimension, x, z))
                    ? PrunePreview.Safety.BLOCKED : PrunePreview.Safety.CLEAR;
        }
    }

    public PruneProtections(Path directory) {
        this.directory = directory.toAbsolutePath().normalize();
    }

    /** Explicitly create the first immutable rule set. */
    public Snapshot initialize(List<Area> areas) throws IOException {
        try (var custody = acquire()) {
            if (Files.exists(file(), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Prune protection catalog already exists");
            }
            return publish(new Snapshot(1, areas));
        }
    }

    public Snapshot read() throws IOException {
        try (var custody = acquire()) {
            return readVerified();
        }
    }

    /** Replace a confirmed revision after administrative inspection, without touching any world files. */
    public Snapshot replace(long expectedRevision, List<Area> areas) throws IOException {
        try (var custody = acquire()) {
            var current = readVerified();
            if (current.revision() != expectedRevision) {
                throw new IOException("Prune protection revision changed");
            }
            return publish(new Snapshot(Math.incrementExact(expectedRevision), areas));
        }
    }

    private Snapshot readVerified() throws IOException {
        Path path = file();
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !path.equals(path.toRealPath())) {
            throw new IOException("Missing or invalid prune protection catalog");
        }
        byte[] raw;
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            raw = input.readNBytes(MAX_BYTES + 1);
        }
        if (raw.length < 48 || raw.length > MAX_BYTES) {
            throw new IOException("Invalid prune protection size");
        }
        int end = raw.length - HASH_BYTES;
        byte[] body = Arrays.copyOf(raw, end);
        if (!MessageDigest.isEqual(Arrays.copyOfRange(raw, end, raw.length), MutationCodec.blake3(body))) {
            throw new IOException("Prune protection integrity verification failed");
        }
        try (var input = new DataInputStream(new ByteArrayInputStream(body))) {
            if (input.readInt() != MAGIC) {
                throw new IOException("Unknown prune protection format");
            }
            long revision = input.readLong();
            int count = input.readInt();
            if (count < 0 || count > MAX_AREAS) {
                throw new IOException("Invalid prune protection count");
            }
            var areas = new ArrayList<Area>();
            UUID prior = null;
            for (int i = 0; i < count; i++) {
                UUID id = readUuid(input);
                if (prior != null && id.compareTo(prior) <= 0) {
                    throw new IOException("Invalid prune protection ordering");
                }
                areas.add(new Area(id, readUuid(input), input.readUTF(),
                        input.readInt(), input.readInt(), input.readInt(), input.readInt()));
                prior = id;
            }
            if (input.read() != -1) {
                throw new IOException("Trailing prune protection bytes");
            }
            return new Snapshot(revision, areas);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid prune protection entry");
        }
    }

    private Snapshot publish(Snapshot snapshot) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeInt(MAGIC);
            out.writeLong(snapshot.revision());
            out.writeInt(snapshot.areas().size());
            for (Area area : snapshot.areas()) {
                writeUuid(out, area.id());
                writeUuid(out, area.world());
                out.writeUTF(area.dimension());
                out.writeInt(area.minX());
                out.writeInt(area.minZ());
                out.writeInt(area.maxX());
                out.writeInt(area.maxZ());
            }
        }
        byte[] bytes = buffer.toByteArray();
        if (bytes.length > MAX_BYTES - HASH_BYTES) {
            throw new IOException("Prune protection exceeds its size limit");
        }
        Path pending = Files.createTempFile(directory, ".prune-protect-", ".part");
        try {
            try (var out = FileChannel.open(pending, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                writeFully(out, ByteBuffer.wrap(bytes));
                writeFully(out, ByteBuffer.wrap(MutationCodec.blake3(bytes)));
                out.force(true);
            }
            Files.move(pending, file(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
        return snapshot;
    }

    private LocalCustody acquire() throws IOException {
        return LocalCustody.acquire(directory.resolve("prune-protections.lock"));
    }

    private Path file() {
        return directory.resolve("prune-protections.fgp");
    }

    private static UUID readUuid(DataInputStream input) throws IOException {
        return new UUID(input.readLong(), input.readLong());
    }

    private static void writeUuid(DataOutputStream out, UUID id) throws IOException {
        out.writeLong(id.getMostSignificantBits());
        out.writeLong(id.getLeastSignificantBits());
    }

    private static void writeFully(FileChannel out, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            out.write(buffer);
        }
    }
}
