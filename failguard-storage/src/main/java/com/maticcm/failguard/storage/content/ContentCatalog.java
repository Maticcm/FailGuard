package com.maticcm.failguard.storage.content;

import com.maticcm.failguard.storage.CommittedHead;
import com.maticcm.failguard.storage.MutationCodec;
import com.maticcm.failguard.storage.fs.LocalCustody;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.bouncycastle.crypto.digests.Blake3Digest;

/** Local immutable payload catalog. Retention inspection never removes a blob. */
public final class ContentCatalog implements AutoCloseable {
    private static final int MAX_PINS = 128;
    private static final int MAX_CHILD_READS = 64;
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final int HASH_BYTES = 32;
    private static final int REFERENCES_MAGIC = 0x46474331;
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final HexFormat HEX = HexFormat.of();
    private static final byte[] RECOVERY_REFERENCE_DOMAIN =
            "FailGuard local recovery reference v1".getBytes(StandardCharsets.US_ASCII);

    public record Blob(String digest, long bytes) {
        public Blob {
            validateDigest(digest);
            if (bytes < 0) {
                throw new IllegalArgumentException("Invalid content length");
            }
        }
    }

    public record Accounting(long storedPayloadBytes, int blobs, int references,
                             List<Blob> withoutRecordedReferences) {
        public Accounting {
            withoutRecordedReferences = List.copyOf(withoutRecordedReferences);
        }
    }

    /** Exact recovery selection supplied by the authority and deployment owners. */
    public record RecoveryGeneration(CommittedHead head, String deploymentManifestId) {
        public RecoveryGeneration {
            Objects.requireNonNull(head);
            validateDigest(deploymentManifestId);
        }

        private String referenceId() {
            return HEX.formatHex(MutationCodec.blake3(
                    ByteBuffer.allocate(RECOVERY_REFERENCE_DOMAIN.length + 6 * Long.BYTES + 2 * HASH_BYTES)
                            .put(RECOVERY_REFERENCE_DOMAIN)
                            .putLong(head.stream().getMostSignificantBits())
                            .putLong(head.stream().getLeastSignificantBits())
                            .putLong(head.epoch())
                            .putLong(head.tick())
                            .putLong(head.operation().getMostSignificantBits())
                            .putLong(head.operation().getLeastSignificantBits())
                            .put(head.digest())
                            .put(HEX.parseHex(deploymentManifestId))
                            .array()));
        }
    }

    /** Bounded read access to a retained recovery generation. The holder owns its lifetime. */
    public static final class RecoveryPin implements AutoCloseable {
        private final RecoveryGeneration generation;
        private final ReadPin pin;

        private RecoveryPin(RecoveryGeneration generation, ReadPin pin) {
            this.generation = generation;
            this.pin = pin;
        }

        public RecoveryGeneration generation() {
            return generation;
        }

        public Map<String, Blob> members() {
            return pin.members();
        }

        public InputStream open(String digest) throws IOException {
            return pin.open(digest);
        }

        @Override
        public void close() throws IOException {
            pin.close();
        }
    }

    /** A temporary reader pin on an immutable and already retained local reference. */
    public final class ReadPin implements AutoCloseable {
        private final String referenceId;
        private final Map<String, Blob> members;
        private final List<FileChannel> readers = new ArrayList<>();
        private boolean closing;

        private ReadPin(String referenceId, Map<String, Blob> members) {
            this.referenceId = referenceId;
            this.members = Map.copyOf(members);
        }

        public String referenceId() {
            return referenceId;
        }

        public Map<String, Blob> members() {
            return members;
        }

        void verifyReference() throws IOException {
            synchronized (ContentCatalog.this) {
                requireOpen();
                if (closing || !readReference(references.resolve(referenceId)).equals(members.keySet())) {
                    throw new IOException("Retained reference no longer matches the held pin");
                }
            }
        }

        public InputStream open(String digest) throws IOException {
            synchronized (ContentCatalog.this) {
                requireOpen();
                if (closing) {
                    throw new IOException("Content read pin is closed");
                }
                Blob blob = members.get(digest);
                if (blob == null) {
                    throw new IOException("Content object is outside the pinned reference");
                }
                int readCount = 0;
                for (ReadPin active : pins) {
                    active.readers.removeIf(reader -> !reader.isOpen());
                    readCount += active.readers.size();
                }
                if (readCount >= MAX_CHILD_READS) {
                    throw new IOException("Content read capacity exhausted");
                }
                Path object = objects.resolve(digest);
                if (regularSize(object) != blob.bytes()) {
                    throw new IOException("Pinned content changed size");
                }
                FileChannel reader = FileChannel.open(object, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                try {
                    var input = Channels.newInputStream(reader);
                    consume(blob, input, null);
                    reader.position(0);
                    readers.add(reader);
                    return new BoundedRead(reader, input, blob.bytes());
                } catch (IOException | RuntimeException | Error failure) {
                    try {
                        reader.close();
                    } catch (IOException closeFailure) {
                        failure.addSuppressed(closeFailure);
                    }
                    throw failure;
                }
            }
        }

        @Override
        public void close() throws IOException {
            synchronized (ContentCatalog.this) {
                closing = true;
                IOException failure = null;
                for (FileChannel reader : readers) {
                    try {
                        reader.close();
                    } catch (IOException closingReader) {
                        if (failure == null) {
                            failure = closingReader;
                        } else {
                            failure.addSuppressed(closingReader);
                        }
                    }
                }
                readers.removeIf(reader -> !reader.isOpen());
                if (readers.isEmpty() && pins.remove(this)) {
                    pinnedMembers -= members.size();
                }
                if (failure != null) {
                    throw failure;
                }
            }
        }
    }

    private static final class BoundedRead extends InputStream {
        private final FileChannel channel;
        private final InputStream source;
        private long remaining;

        private BoundedRead(FileChannel channel, InputStream source, long remaining) {
            this.channel = channel;
            this.source = source;
            this.remaining = remaining;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) == -1 ? -1 : Byte.toUnsignedInt(one[0]);
        }

        @Override
        public int read(byte[] destination, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, destination.length);
            if (!channel.isOpen()) {
                throw new ClosedChannelException();
            }
            if (length == 0) {
                return 0;
            }
            if (remaining == 0) {
                return -1;
            }
            int read = source.read(destination, offset, (int) Math.min(length, remaining));
            if (read < 0) {
                throw new IOException("Incomplete pinned content object");
            }
            remaining -= read;
            return read;
        }

        @Override public void close() throws IOException {
            channel.close();
        }
    }

    private record Reachability(HashSet<String> digests, int references, int memberships) {
    }

    /** Keeps custody across provider calls without occupying the catalog monitor. */
    final class RecoveryPreparation implements AutoCloseable {
        private RecoveryPreparation() {
        }

        @Override
        public void close() {
            synchronized (ContentCatalog.this) {
                if (preparation == this) {
                    preparation = null;
                }
            }
        }
    }

    private final Path objects;
    private final Path references;
    private final int maxObjects;
    private final long maxBlobBytes;
    private final long maxPayloadBytes;
    private final LocalCustody custody;
    private final HashSet<ReadPin> pins = new HashSet<>();
    private RecoveryPreparation preparation;
    private int pinnedMembers;

    private ContentCatalog(Path root, int maxObjects, long maxBlobBytes, long maxPayloadBytes, LocalCustody custody)
            throws IOException {
        this.objects = requireChildDirectory(root, "blobs");
        this.references = requireChildDirectory(root, "refs");
        this.maxObjects = maxObjects;
        this.maxBlobBytes = maxBlobBytes;
        this.maxPayloadBytes = maxPayloadBytes;
        this.custody = custody;
    }

    public static ContentCatalog open(Path directory, int maxObjects, long maxBlobBytes, long maxPayloadBytes)
            throws IOException {
        if (maxObjects < 1 || maxObjects > 200_000 || maxBlobBytes < 0 || maxPayloadBytes < 0) {
            throw new IllegalArgumentException("Invalid content catalog limits");
        }
        Path root = directory.toAbsolutePath().normalize();
        requireDirectory(root);
        var custody = LocalCustody.acquire(root.resolve("catalog.lock"));
        try {
            return new ContentCatalog(root, maxObjects, maxBlobBytes, maxPayloadBytes, custody);
        } catch (IOException | RuntimeException | Error failure) {
            try {
                custody.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    /** Writes a verified blob once. The caller retains ownership of the supplied input stream. */
    public synchronized void put(Blob blob, InputStream input) throws IOException {
        requireOpen();
        checkBlobLimit(blob);
        Path object = objects.resolve(blob.digest());
        if (Files.exists(object, LinkOption.NOFOLLOW_LINKS)) {
            verify(blob);
            return;
        }
        var accounting = inspect();
        if (accounting.blobs() == maxObjects || blob.bytes() > maxPayloadBytes - accounting.storedPayloadBytes()) {
            throw new IOException("Content catalog has no capacity for this payload");
        }
        publish(objects, object, channel -> consume(blob, input, channel));
    }

    public synchronized boolean containsVerified(Blob blob) throws IOException {
        requireOpen();
        checkBlobLimit(blob);
        if (!Files.exists(objects.resolve(blob.digest()), LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        verify(blob);
        return true;
    }

    public synchronized void copyVerified(Blob blob, OutputStream output) throws IOException {
        requireOpen();
        checkBlobLimit(blob);
        verify(blob);
        try (var input = Files.newInputStream(objects.resolve(blob.digest()), LinkOption.NOFOLLOW_LINKS)) {
            long remaining = blob.bytes();
            byte[] buffer = new byte[BUFFER_BYTES];
            while (remaining > 0) {
                checkInterrupted();
                int read = input.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                if (read <= 0) {
                    throw new IOException("Stored content changed during copy");
                }
                output.write(buffer, 0, read);
                remaining -= read;
            }
        }
    }

    /** A reference ID is supplied by the owning deployment or checkpoint layer. */
    public synchronized void retain(String referenceId, Collection<Blob> blobs) throws IOException {
        requireOpen();
        validateDigest(referenceId);
        if (blobs.size() > maxObjects) {
            throw new IllegalArgumentException("Too many retained content objects");
        }
        var digests = new TreeSet<String>();
        for (Blob blob : blobs) {
            checkBlobLimit(blob);
            verify(blob);
            digests.add(blob.digest());
        }
        Path reference = references.resolve(referenceId);
        if (Files.exists(reference, LinkOption.NOFOLLOW_LINKS)) {
            if (!digests.equals(readReference(reference))) {
                throw new IOException("Content reference identity is already bound to different objects");
            }
            return;
        }
        Reachability existing = readReachability();
        if (existing.references() == maxObjects || digests.size() > maxObjects * 8 - existing.memberships()) {
            throw new IOException("Content catalog has no capacity for this reference");
        }
        publish(references, reference, channel -> {
            var bytes = ByteBuffer.allocate(Integer.BYTES * 2 + (digests.size() + 1) * HASH_BYTES);
            bytes.putInt(REFERENCES_MAGIC).putInt(digests.size()).put(HEX.parseHex(referenceId));
            digests.forEach(digest -> bytes.put(HEX.parseHex(digest)));
            byte[] hash = MutationCodec.blake3(bytes.array());
            writeFully(channel, bytes.flip());
            writeFully(channel, ByteBuffer.wrap(hash));
        });
    }

    /** Retains the caller's verified payloads under the exact recovery selection. */
    public void retainRecovery(RecoveryGeneration generation, Collection<Blob> blobs) throws IOException {
        retain(generation.referenceId(), blobs);
    }

    /** Pins only a retained selection that matches every committed-head field and the deployment digest. */
    public RecoveryPin pinRecovery(RecoveryGeneration generation) throws IOException {
        return new RecoveryPin(generation, pin(generation.referenceId()));
    }

    synchronized RecoveryPreparation beginRecoveryPreparation() throws IOException {
        requireOpen();
        if (preparation != null) {
            throw new IOException("Content catalog already has an active recovery preparation");
        }
        preparation = new RecoveryPreparation();
        return preparation;
    }

    static long referenceBytes(int members) {
        return 2L * Integer.BYTES + (members + 2L) * HASH_BYTES;
    }

    /** Reestablish the file-force barrier for a catalog-published generation, including reused objects. */
    synchronized void forceRetainedFiles(ReadPin pin) throws IOException {
        requireOpen();
        if (!pins.contains(pin) || pin.closing) {
            throw new IOException("Content read pin is not active in this catalog");
        }
        for (Blob blob : pin.members.values()) {
            forceFile(objects.resolve(blob.digest()));
        }
        forceFile(references.resolve(pin.referenceId));
    }

    private static void forceFile(Path file) throws IOException {
        checkInterrupted();
        regularSize(file);
        try (var channel = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    public synchronized ReadPin pin(String referenceId) throws IOException {
        requireOpen();
        validateDigest(referenceId);
        if (pins.size() == MAX_PINS) {
            throw new IOException("Content read pin capacity exhausted");
        }
        var digests = readReference(references.resolve(referenceId));
        if (digests.size() > maxObjects * 4 - pinnedMembers) {
            throw new IOException("Content pinned membership capacity exhausted");
        }
        var members = new TreeMap<String, Blob>();
        for (String digest : digests) {
            var blob = new Blob(digest, regularSize(objects.resolve(digest)));
            checkBlobLimit(blob);
            members.put(digest, blob);
        }
        var pin = new ReadPin(referenceId, members);
        pins.add(pin);
        pinnedMembers += members.size();
        return pin;
    }

    /** Inspect recorded reachability. Unreferenced blobs can still be needed by unfinished work. */
    public synchronized Accounting inspect() throws IOException {
        requireOpen();
        Reachability retained = readReachability();
        var referenced = retained.digests();
        long stored = 0;
        int count = 0;
        var unreferenced = new ArrayList<Blob>();
        try (var files = Files.newDirectoryStream(objects)) {
            for (Path file : files) {
                if (isPending(file)) {
                    continue;
                }
                checkInterrupted();
                String digest = file.getFileName().toString();
                if (++count > maxObjects || !DIGEST.matcher(digest).matches()) {
                    throw new IOException("Invalid content object catalog");
                }
                var blob = new Blob(digest, regularSize(file));
                checkBlobLimit(blob);
                if (blob.bytes() > Long.MAX_VALUE - stored) {
                    throw new IOException("Content byte accounting overflow");
                }
                stored += blob.bytes();
                if (!referenced.remove(digest)) {
                    unreferenced.add(blob);
                }
            }
        }
        if (!referenced.isEmpty()) {
            throw new IOException("A retained content reference has missing objects");
        }
        unreferenced.sort(Comparator.comparing(Blob::digest));
        return new Accounting(stored, count, retained.references(), unreferenced);
    }

    @Override
    public synchronized void close() throws IOException {
        if (preparation != null) {
            throw new IOException("Content catalog has an active recovery preparation");
        }
        if (!pins.isEmpty()) {
            throw new IOException("Content catalog has open reader pins");
        }
        custody.close();
    }

    private void verify(Blob blob) throws IOException {
        Path path = objects.resolve(blob.digest());
        if (regularSize(path) != blob.bytes()) {
            throw new IOException("Stored content length mismatch");
        }
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            consume(blob, input, null);
        }
    }

    private TreeSet<String> readReference(Path path) throws IOException {
        int footer = HASH_BYTES;
        int header = Integer.BYTES * 2 + HASH_BYTES;
        int limit = header + maxObjects * HASH_BYTES + footer;
        long size = regularSize(path);
        if (size < header + footer || size > limit) {
            throw new IOException("Invalid content reference length");
        }
        byte[] raw;
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            raw = input.readNBytes(limit + 1);
        }
        if (raw.length != size) {
            throw new IOException("Content reference changed while reading");
        }
        int end = raw.length - footer;
        var body = Arrays.copyOf(raw, end);
        byte[] expected = Arrays.copyOfRange(raw, end, raw.length);
        if (!MessageDigest.isEqual(expected, MutationCodec.blake3(body))) {
            throw new IOException("Content reference integrity check failed");
        }
        var input = ByteBuffer.wrap(body);
        int magic = input.getInt();
        int count = input.getInt();
        byte[] digest = new byte[HASH_BYTES];
        input.get(digest);
        if (magic != REFERENCES_MAGIC || count < 0 || count > maxObjects || end != header + count * HASH_BYTES
                || !path.getFileName().toString().equals(HEX.formatHex(digest))) {
            throw new IOException("Invalid content reference header");
        }
        var identities = new TreeSet<String>();
        String previous = "";
        for (int i = 0; i < count; i++) {
            checkInterrupted();
            input.get(digest);
            String member = HEX.formatHex(digest);
            if (member.compareTo(previous) <= 0) {
                throw new IOException("Noncanonical content reference");
            }
            identities.add(member);
            previous = member;
        }
        return identities;
    }

    private Reachability readReachability() throws IOException {
        var referenced = new HashSet<String>();
        int referenceCount = 0;
        int memberships = 0;
        try (var files = Files.newDirectoryStream(references)) {
            for (Path reference : files) {
                if (isPending(reference)) {
                    continue;
                }
                checkInterrupted();
                if (++referenceCount > maxObjects || !DIGEST.matcher(reference.getFileName().toString()).matches()) {
                    throw new IOException("Invalid content reference catalog");
                }
                var members = readReference(reference);
                memberships += members.size();
                if (memberships > maxObjects * 8) {
                    throw new IOException("Too many retained content memberships to inspect");
                }
                for (String digest : members) {
                    referenced.add(digest);
                    if (referenced.size() > maxObjects) {
                        throw new IOException("Content reachability exceeds catalog bounds");
                    }
                }
            }
        }
        return new Reachability(referenced, referenceCount, memberships);
    }

    private void requireOpen() throws IOException {
        if (!custody.isValid()) {
            throw new IOException("Content catalog is closed");
        }
        checkInterrupted();
        requireDirectory(objects);
        requireDirectory(references);
    }

    private void checkBlobLimit(Blob blob) throws IOException {
        if (blob.bytes() > maxBlobBytes) {
            throw new IOException("Content object exceeds its byte limit");
        }
    }

    private static void consume(Blob blob, InputStream input, FileChannel output) throws IOException {
        var digest = new Blake3Digest();
        byte[] buffer = new byte[BUFFER_BYTES];
        long remaining = blob.bytes();
        while (remaining > 0) {
            checkInterrupted();
            int read = input.read(buffer, 0, (int) Math.min(remaining, buffer.length));
            if (read <= 0) {
                throw new IOException("Incomplete content object");
            }
            digest.update(buffer, 0, read);
            if (output != null) {
                writeFully(output, ByteBuffer.wrap(buffer, 0, read));
            }
            remaining -= read;
        }
        byte[] identity = new byte[HASH_BYTES];
        digest.doFinal(identity, 0);
        if (input.read() != -1 || !HEX.formatHex(identity).equals(blob.digest())) {
            throw new IOException("Content object digest or length mismatch");
        }
    }

    private static void publish(Path directory, Path target, Writer writer) throws IOException {
        Path pending = directory.resolve(".write.part");
        Files.deleteIfExists(pending);
        try {
            try (var file = FileChannel.open(pending, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                writer.write(file);
                file.force(true);
            }
            checkInterrupted();
            Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private static boolean isPending(Path file) {
        return file.getFileName().toString().equals(".write.part");
    }

    private static void writeFully(FileChannel output, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            output.write(buffer);
        }
    }

    private static Path requireChildDirectory(Path root, String name) throws IOException {
        Path path = root.resolve(name);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(path);
        }
        requireDirectory(path);
        return path;
    }

    private static void requireDirectory(Path path) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || !path.equals(path.toRealPath())) {
            throw new IOException("Content catalog must use a real private directory");
        }
    }

    private static long regularSize(Path file) throws IOException {
        var attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || !file.equals(file.toRealPath())) {
            throw new IOException("Content catalog object is not a regular file");
        }
        return attributes.size();
    }

    private static void validateDigest(String value) {
        if (value == null || !DIGEST.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid BLAKE3 identity");
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Content catalog operation interrupted");
        }
    }

    @FunctionalInterface
    private interface Writer {
        void write(FileChannel channel) throws IOException;
    }
}
