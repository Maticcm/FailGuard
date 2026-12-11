package com.maticcm.failguard.storage.sync;

import com.maticcm.failguard.storage.MutationCodec;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/** Immutable deployment membership. The manifest ID is the digest of its canonical bytes. */
public final class DeploymentManifest {
    public static final int VERSION = 1;
    public static final int MAX_BYTES = 32 * 1024 * 1024;
    public static final int MAX_ENTRIES = 200_000;
    private static final int MAGIC = 0x4647444D; // FGDM
    private static final int HASH_BYTES = 32;
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final HexFormat HEX = HexFormat.of();

    public record Artifact(InventoryPolicy.Category category, String digest, long size) {
        public Artifact {
            Objects.requireNonNull(category);
            validateDigest(digest);
            if (size < 0 || !deploymentCategory(category)) {
                throw new IllegalArgumentException("Invalid deployment artifact");
            }
        }

        public static Artifact verify(InventoryPolicy policy, Path snapshot, ArtifactPath path,
                                      String approvedDigest, long maxBytes) throws IOException {
            validateDigest(approvedDigest);
            var decision = policy.classify(path);
            if (decision.disposition() != InventoryPolicy.Disposition.OFFLINE_STAGING) {
                throw new IOException("Artifact path is ineligible for offline staging");
            }
            var observed = StableFileHash.observe(snapshot, path, maxBytes);
            if (!observed.digest().equals(approvedDigest)) {
                throw new IOException("Artifact differs from the approved bytes");
            }
            return new Artifact(decision.category(), observed.digest(), observed.size());
        }

        private static boolean deploymentCategory(InventoryPolicy.Category category) {
            return switch (category) {
                case PLUGIN_JAR, PLUGIN_CONFIGURATION, PLUGIN_DATA, SERVER_SOFTWARE, SERVER_CONFIGURATION,
                     RESOURCE_PACK, DATAPACK, STARTUP_SCRIPT -> true;
                default -> false;
            };
        }
    }

    /** A null artifact represents a deletion tombstone. */
    public record Entry(long revision, Artifact artifact) {
        public Entry {
            if (revision < 1) {
                throw new IllegalArgumentException("Invalid artifact revision");
            }
        }

        public boolean deleted() {
            return artifact == null;
        }
    }

    private final UUID source;
    private final UUID deployment;
    private final long generation;
    private final long createdEpochMillis;
    private final String parent;
    private final NavigableMap<ArtifactPath, Entry> entries;
    private final int encodedSize;
    private volatile String id;

    private DeploymentManifest(UUID source, UUID deployment, long generation, long createdEpochMillis,
                               String parent, TreeMap<ArtifactPath, Entry> entries) {
        this.source = Objects.requireNonNull(source);
        this.deployment = Objects.requireNonNull(deployment);
        if (generation < 1 || createdEpochMillis < 0 || (generation == 1) != (parent == null)) {
            throw new IllegalArgumentException("Invalid deployment generation");
        }
        if (parent != null) {
            validateDigest(parent);
        }
        this.generation = generation;
        this.createdEpochMillis = createdEpochMillis;
        this.parent = parent;
        this.entries = Collections.unmodifiableNavigableMap(entries);
        this.encodedSize = validateEntries();
    }

    /** Builds a new generation from a complete, verified membership supplied by the caller. */
    public static DeploymentManifest create(UUID source, UUID deployment, long createdEpochMillis,
                                            Map<ArtifactPath, Artifact> membership, DeploymentManifest previous) {
        if (membership.size() > MAX_ENTRIES) {
            throw new IllegalArgumentException("Manifest entry limit exceeded");
        }
        long next = previous == null ? 1 : Math.incrementExact(previous.generation);
        var entries = new TreeMap<ArtifactPath, Entry>();
        for (var member : membership.entrySet()) {
            Artifact current = Objects.requireNonNull(member.getValue());
            Entry old = previous == null ? null : previous.entries.get(member.getKey());
            entries.put(member.getKey(), old != null && current.equals(old.artifact())
                    ? old : new Entry(next, current));
        }
        if (previous != null) {
            previous.entries.forEach((path, old) -> entries.putIfAbsent(path,
                    old.deleted() ? old : new Entry(next, null)));
        }
        var result = new DeploymentManifest(source, deployment, next, createdEpochMillis,
                previous == null ? null : previous.id(), entries);
        if (previous != null) {
            result.requireSuccessorOf(previous);
        }
        return result;
    }

    public String id() {
        String observed = id;
        if (observed == null) {
            observed = HEX.formatHex(MutationCodec.blake3(encode()));
            id = observed;
        }
        return observed;
    }

    public UUID source() { return source; }
    public UUID deployment() { return deployment; }
    public long generation() { return generation; }
    public long createdEpochMillis() { return createdEpochMillis; }
    public String parent() { return parent; }
    public NavigableMap<ArtifactPath, Entry> entries() { return entries; }

    /** Verify a direct extension of a head that the caller already trusts. */
    public void requireSuccessorOf(DeploymentManifest previous) {
        if (!source.equals(previous.source) || !deployment.equals(previous.deployment)
                || generation != Math.incrementExact(previous.generation) || !previous.id().equals(parent)
                || !entries.keySet().containsAll(previous.entries.keySet())) {
            throw new IllegalArgumentException("Manifest does not extend the supplied deployment head");
        }
        entries.forEach((path, entry) -> {
            Entry old = previous.entries.get(path);
            boolean unchanged = old != null && Objects.equals(old.artifact(), entry.artifact());
            long expectedRevision = unchanged ? old.revision() : generation;
            if (entry.revision() != expectedRevision || (old == null && entry.deleted())) {
                throw new IllegalArgumentException("Invalid artifact revision or tombstone");
            }
        });
    }

    public byte[] encode() {
        var out = ByteBuffer.allocate(encodedSize);
        out.putInt(MAGIC).putInt(VERSION);
        writeId(out, source);
        writeId(out, deployment);
        out.putLong(generation).putLong(createdEpochMillis);
        if (parent != null) {
            out.put(HEX.parseHex(parent));
        }
        out.putInt(entries.size());
        for (var item : entries.entrySet()) {
            writeAscii(out, item.getKey().value());
            Entry entry = item.getValue();
            out.putLong(entry.revision());
            out.put((byte) (entry.deleted() ? 0 : 1));
            if (!entry.deleted()) {
                writeAscii(out, entry.artifact().category().name());
                out.put(HEX.parseHex(entry.artifact().digest())).putLong(entry.artifact().size());
            }
        }
        return out.array();
    }

    public static DeploymentManifest decode(byte[] bytes) throws IOException {
        if (bytes.length > MAX_BYTES) {
            throw new IOException("Manifest byte limit exceeded");
        }
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readInt() != MAGIC || in.readInt() != VERSION) {
                throw new IOException("Unsupported deployment manifest format");
            }
            UUID source = new UUID(in.readLong(), in.readLong());
            UUID deployment = new UUID(in.readLong(), in.readLong());
            long generation = in.readLong();
            long created = in.readLong();
            String parent = generation == 1 ? null : readDigest(in);
            int count = in.readInt();
            if (count < 0 || count > MAX_ENTRIES) {
                throw new IOException("Invalid deployment manifest entry count");
            }
            var entries = new TreeMap<ArtifactPath, Entry>();
            ArtifactPath previous = null;
            for (int i = 0; i < count; i++) {
                var path = new ArtifactPath(readAscii(in, 512));
                if (previous != null && previous.compareTo(path) >= 0) {
                    throw new IOException("Deployment manifest entries are not strictly ordered");
                }
                long revision = in.readLong();
                Artifact artifact = switch (in.readUnsignedByte()) {
                    case 0 -> null;
                    case 1 -> new Artifact(InventoryPolicy.Category.valueOf(readAscii(in, 32)),
                            readDigest(in), in.readLong());
                    default -> throw new IOException("Invalid deployment manifest entry type");
                };
                entries.put(path, new Entry(revision, artifact));
                previous = path;
            }
            if (in.read() != -1) {
                throw new IOException("Trailing deployment manifest bytes");
            }
            return new DeploymentManifest(source, deployment, generation, created, parent, entries);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid deployment manifest value", invalid);
        }
    }

    static void validateDigest(String value) {
        if (value == null || !DIGEST.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid BLAKE3 identity");
        }
    }

    private int validateEntries() {
        if (entries.size() > MAX_ENTRIES) {
            throw new IllegalArgumentException("Manifest entry limit exceeded");
        }
        int bytes = Integer.BYTES * 3 + Long.BYTES * 6 + (parent == null ? 0 : HASH_BYTES);
        var portable = new TreeMap<String, ArtifactPath>();
        for (var item : entries.entrySet()) {
            ArtifactPath path = item.getKey();
            Entry entry = item.getValue();
            if (entry.revision() > generation || (generation == 1 && entry.deleted())) {
                throw new IllegalArgumentException("Invalid entry for deployment generation");
            }
            bytes += Short.BYTES + path.value().length() + Long.BYTES + 1;
            if (!entry.deleted()) {
                bytes += Short.BYTES + entry.artifact().category().name().length() + HASH_BYTES + Long.BYTES;
            }
            if (bytes > MAX_BYTES || portable.put(path.portableKey(), path) != null) {
                throw new IllegalArgumentException("Manifest is oversized or contains a case collision");
            }
        }
        String previous = "";
        for (var item : portable.entrySet()) {
            if (entries.get(item.getValue()).deleted()) {
                continue;
            }
            String key = item.getKey();
            String path = item.getValue().value();
            for (int end = key.indexOf('/'); end >= 0; end = key.indexOf('/', end + 1)) {
                String prefix = key.substring(0, end);
                ArtifactPath file = portable.get(prefix);
                if (file != null && !entries.get(file).deleted()) {
                    throw new IllegalArgumentException("A live deployment file cannot also be a directory");
                }
                if (previous.length() > end && previous.charAt(end) == '/'
                        && previous.regionMatches(true, 0, path, 0, end)
                        && !previous.regionMatches(0, path, 0, end)) {
                    throw new IllegalArgumentException("Deployment directories contain a case collision");
                }
            }
            previous = path;
        }
        return bytes;
    }

    private static void writeId(ByteBuffer out, UUID id) {
        out.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
    }

    private static void writeAscii(ByteBuffer out, String text) {
        byte[] raw = text.getBytes(StandardCharsets.US_ASCII);
        out.putShort((short) raw.length).put(raw);
    }

    private static String readAscii(DataInputStream in, int maxLength) throws IOException {
        int length = in.readUnsignedShort();
        if (length == 0 || length > maxLength) {
            throw new IOException("Invalid deployment manifest string length");
        }
        byte[] raw = new byte[length];
        in.readFully(raw);
        return new String(raw, StandardCharsets.US_ASCII);
    }

    private static String readDigest(DataInputStream in) throws IOException {
        byte[] raw = new byte[HASH_BYTES];
        in.readFully(raw);
        return HEX.formatHex(raw);
    }
}
