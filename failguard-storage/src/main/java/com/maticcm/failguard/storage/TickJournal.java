package com.maticcm.failguard.storage;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Single-writer local journal. The caller must reconcile prepared records with the authoritative
 * decision store before recording decisions or adopting a new epoch. Force is local durability.
 */
public final class TickJournal implements AutoCloseable {
    private static final int MAGIC = 0x46474A31;
    private static final int HEADER_BYTES = 12;
    private static final int EPOCH = 1;
    private static final int PREPARE = 2;
    private static final int COMMIT = 3;
    private static final int ABORT = 4;
    private static final int MAX_FRAME = 1 + MutationCodec.MAX_BYTES;
    private static final Set<Path> LOCAL_WRITERS = new HashSet<>();
    public static final long DEFAULT_LIMIT = 64L * 1024 * 1024;

    public enum State { PREPARED, COMMITTED, ABORTED }

    private record Entry(TickMutation mutation, State state) {
    }

    private final FileChannel file;
    private final Path writerPath;
    private final UUID stream;
    private final long limit;
    private final Map<UUID, Entry> entries = new HashMap<>();
    private final NavigableMap<Long, TickMutation> committed = new TreeMap<>();
    private long epoch;
    private long lastTick;
    private long head;
    private TickMutation pending;
    private boolean unusable;
    private boolean closed;

    public static TickJournal open(Path path, UUID stream, long maxBytes) throws IOException {
        return open(path, stream, maxBytes, false);
    }

    static TickJournal openSeed(Path path, UUID stream, long maxBytes) throws IOException {
        return open(path, stream, maxBytes, true);
    }

    private static TickJournal open(Path path, UUID stream, long maxBytes, boolean strict) throws IOException {
        Objects.requireNonNull(stream);
        if (maxBytes <= 0 || maxBytes > DEFAULT_LIMIT) {
            throw new IllegalArgumentException("Invalid journal size cap");
        }
        Path reserved = reserveWriter(path);
        FileChannel channel = null;
        try {
            channel = strict ? FileChannel.open(reserved, READ, WRITE, LinkOption.NOFOLLOW_LINKS)
                    : FileChannel.open(reserved, CREATE, READ, WRITE);
            if (channel.tryLock() == null) {
                throw new IOException("Journal already has a writer");
            }
            var journal = new TickJournal(channel, reserved, stream, maxBytes);
            journal.recover(strict);
            return journal;
        } catch (IOException | RuntimeException | Error failure) {
            try {
                if (channel != null) {
                    channel.close();
                }
            } catch (IOException closeError) {
                failure.addSuppressed(closeError);
            } finally {
                releaseWriter(reserved);
            }
            throw failure;
        }
    }

    private static Path reserveWriter(Path requested) throws IOException {
        Path absolute = requested.toAbsolutePath();
        if (absolute.getParent() == null) {
            throw new IOException("Journal path has no parent directory");
        }
        Path path = absolute.getParent().toRealPath().resolve(absolute.getFileName());
        synchronized (LOCAL_WRITERS) {
            // Opening and closing a second descriptor on POSIX can drop this JVM's existing lock.
            for (Path writer : LOCAL_WRITERS) {
                if (path.equals(writer) || (Files.exists(path) && Files.exists(writer) && Files.isSameFile(path, writer))) {
                    throw new IOException("Journal already has a writer");
                }
            }
            LOCAL_WRITERS.add(path);
        }
        return path;
    }

    private static void releaseWriter(Path path) {
        synchronized (LOCAL_WRITERS) {
            LOCAL_WRITERS.remove(path);
        }
    }

    private TickJournal(FileChannel file, Path writerPath, UUID stream, long limit) {
        this.file = file;
        this.writerPath = writerPath;
        this.stream = stream;
        this.limit = limit;
    }

    public synchronized void adoptEpoch(long nextEpoch) throws IOException {
        ensureUsable();
        if (nextEpoch == epoch && epoch > 0) {
            return;
        }
        validateEpoch(nextEpoch);
        var body = ByteBuffer.allocate(25).put((byte) EPOCH);
        MutationCodec.putId(body, stream);
        append(body.putLong(nextEpoch).array(), 0);
        epoch = nextEpoch;
    }

    public synchronized State prepare(TickMutation mutation) throws IOException {
        ensureUsable();
        requireFence(mutation.epoch());
        requireStream(mutation.stream());
        Entry known = entries.get(mutation.operation());
        if (known != null) {
            if (!known.mutation().equals(mutation)) {
                throw new IllegalArgumentException("Operation identity reused with different state");
            }
            return known.state();
        }
        validatePrepare(mutation);
        byte[] encoded = MutationCodec.encode(mutation);
        // Reserve room for the decision before acknowledging prepared durability.
        append(ByteBuffer.allocate(1 + encoded.length).put((byte) PREPARE).put(encoded).array(),
                HEADER_BYTES + 25 + MutationCodec.HASH_BYTES);
        applyPrepare(mutation);
        return State.PREPARED;
    }

    public synchronized void recordDecision(long fencedEpoch, UUID operation, State decision) throws IOException {
        ensureUsable();
        requireFence(fencedEpoch);
        Entry entry = validateDecision(operation, decision, fencedEpoch);
        if (entry.state() == decision) {
            return;
        }
        var body = ByteBuffer.allocate(25).put((byte) (decision == State.COMMITTED ? COMMIT : ABORT));
        body.putLong(fencedEpoch);
        MutationCodec.putId(body, operation);
        append(body.array(), 0);
        applyDecision(operation, decision, entry);
    }

    /** Returns ordered after-images following a known committed checkpoint (zero denotes genesis). */
    public synchronized List<TickMutation> replayAfter(long checkpoint) {
        ensureUsable();
        if (checkpoint != 0 && !committed.containsKey(checkpoint)) {
            throw new IllegalArgumentException("Unknown committed checkpoint");
        }
        return List.copyOf(committed.tailMap(checkpoint, false).values());
    }

    public UUID stream() {
        return stream;
    }

    /** Available to offline recovery while it holds exclusive access to this journal. */
    public synchronized java.util.Optional<TickMutation> pending() {
        ensureUsable();
        return java.util.Optional.ofNullable(pending);
    }

    public synchronized State state(UUID operation) {
        ensureUsable();
        Entry entry = entries.get(operation);
        return entry == null ? null : entry.state();
    }

    private void validateEpoch(long nextEpoch) {
        if (nextEpoch <= epoch || pending != null) {
            throw new IllegalStateException("Epoch must advance after reconciling the pending operation");
        }
    }

    private void requireFence(long candidate) {
        if (candidate <= 0 || candidate != epoch) {
            throw new IllegalStateException("Ownership epoch mismatch");
        }
    }

    private void requireStream(UUID candidate) {
        if (!stream.equals(candidate)) {
            throw new IllegalArgumentException("Journal stream mismatch");
        }
    }

    private void validatePrepare(TickMutation mutation) {
        if (pending != null || mutation.tick() <= lastTick || mutation.parent() != head) {
            throw new IllegalStateException("Mutation does not extend the committed head in attempt order");
        }
    }

    private void applyPrepare(TickMutation mutation) {
        entries.put(mutation.operation(), new Entry(mutation, State.PREPARED));
        pending = mutation;
        lastTick = mutation.tick();
    }

    private Entry validateDecision(UUID operation, State decision, long fencedEpoch) {
        if (decision != State.COMMITTED && decision != State.ABORTED) {
            throw new IllegalArgumentException("Expected a terminal decision");
        }
        Entry entry = entries.get(operation);
        if (entry == null || entry.mutation().epoch() != fencedEpoch
                || (entry.state() != State.PREPARED && entry.state() != decision)) {
            throw new IllegalStateException("Decision does not match a prepared operation");
        }
        return entry;
    }

    private void applyDecision(UUID operation, State decision, Entry entry) {
        entries.put(operation, new Entry(entry.mutation(), decision));
        if (decision == State.COMMITTED) {
            committed.put(entry.mutation().tick(), entry.mutation());
            head = entry.mutation().tick();
        }
        pending = null;
    }

    static long seedMemberBytes(long encodedBytes, boolean newEpoch) {
        int envelope = HEADER_BYTES + MutationCodec.HASH_BYTES;
        int metadataFrame = envelope + 25;
        return envelope + 1 + encodedBytes + metadataFrame + (newEpoch ? metadataFrame : 0);
    }

    private void recover(boolean strict) throws IOException {
        long size = file.size();
        if (size > limit) {
            throw new IOException("Journal exceeds configured size cap");
        }
        while (file.position() < size) {
            long start = file.position();
            if (size - start < HEADER_BYTES) {
                handleTail(start, strict);
                break;
            }
            ByteBuffer header = read(HEADER_BYTES);
            int magic = header.getInt();
            int length = header.getInt();
            if (magic != MAGIC || length <= 0 || length > MAX_FRAME || header.getInt() != ~length) {
                throw new IOException("Invalid journal frame header at " + start);
            }
            if (size - file.position() < length + MutationCodec.HASH_BYTES) {
                handleTail(start, strict);
                break;
            }
            byte[] body = read(length).array();
            if (!MessageDigest.isEqual(read(MutationCodec.HASH_BYTES).array(), MutationCodec.blake3(body))) {
                throw new IOException("Journal frame digest mismatch at " + start);
            }
            try {
                recoverFrame(body);
            } catch (RuntimeException error) {
                throw new IOException("Invalid journal transition at " + start, error);
            }
        }
        // A complete frame from an interrupted writer can still be in the OS cache.
        file.force(true);
    }

    private void recoverFrame(byte[] body) {
        ByteBuffer data = ByteBuffer.wrap(body);
        int type = data.get();
        switch (type) {
            case EPOCH -> {
                requireMetadataSize(data);
                requireStream(MutationCodec.getId(data));
                long next = data.getLong();
                validateEpoch(next);
                epoch = next;
            }
            case PREPARE -> {
                byte[] payload = new byte[data.remaining()];
                data.get(payload);
                TickMutation mutation = MutationCodec.decode(payload);
                requireStream(mutation.stream());
                requireFence(mutation.epoch());
                if (entries.containsKey(mutation.operation())) {
                    throw new IllegalArgumentException("Duplicate journal operation");
                }
                validatePrepare(mutation);
                applyPrepare(mutation);
            }
            case COMMIT, ABORT -> {
                requireMetadataSize(data);
                long decisionEpoch = data.getLong();
                UUID operation = MutationCodec.getId(data);
                requireFence(decisionEpoch);
                State decision = type == COMMIT ? State.COMMITTED : State.ABORTED;
                Entry entry = validateDecision(operation, decision, decisionEpoch);
                if (entry.state() != State.PREPARED) {
                    throw new IllegalArgumentException("Duplicate journal decision");
                }
                applyDecision(operation, decision, entry);
            }
            default -> throw new IllegalArgumentException("Unknown journal frame type");
        }
    }

    private static void requireMetadataSize(ByteBuffer data) {
        if (data.remaining() != 24) {
            throw new IllegalArgumentException("Invalid journal metadata length");
        }
    }

    private ByteBuffer read(int size) throws IOException {
        ByteBuffer target = ByteBuffer.allocate(size);
        while (target.hasRemaining()) {
            if (file.read(target) < 0) {
                throw new EOFException("Journal was shortened during recovery");
            }
        }
        return target.flip();
    }

    private void handleTail(long offset, boolean strict) throws IOException {
        if (strict) {
            throw new EOFException("Detached journal seed contains an incomplete frame");
        }
        file.truncate(offset);
        file.position(offset);
    }

    private void append(byte[] body, int reserve) throws IOException {
        int length = body.length;
        int frameSize = HEADER_BYTES + length + MutationCodec.HASH_BYTES;
        if (frameSize + reserve > limit - file.position()) {
            throw new IOException("Journal size cap reached");
        }
        var frame = ByteBuffer.allocate(frameSize)
                .putInt(MAGIC).putInt(length).putInt(~length).put(body).put(MutationCodec.blake3(body)).flip();
        try {
            while (frame.hasRemaining()) {
                file.write(frame);
            }
            file.force(true);
        } catch (IOException error) {
            unusable = true;
            throw error;
        }
    }

    private void ensureUsable() {
        if (unusable || !file.isOpen()) {
            throw new IllegalStateException("Journal requires reopening");
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (!closed) {
            try {
                file.close();
            } finally {
                closed = true;
                releaseWriter(writerPath);
            }
        }
    }
}
