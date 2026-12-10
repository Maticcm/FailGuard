package com.maticcm.failguard.storage.transfer;

import com.maticcm.failguard.storage.MutationCodec;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import org.bouncycastle.crypto.digests.Blake3Digest;

/** Synchronous transfer receiver for one verified plan under a private staging root. */
public final class ChunkTransfer implements AutoCloseable {
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final int HASH_BYTES = 32;
    private static final int MAX_CHUNK_BYTES = 4 * 1024 * 1024;
    private static final int MAX_CHUNKS = 16_384;
    private static final int ID_DOMAIN = 0x46475431; // FGT1
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final HexFormat HEX = HexFormat.of();

    public record Plan(long bytes, int chunkBytes, String digest, List<String> chunkDigests) {
        public Plan {
            if (bytes < 0 || chunkBytes < 1 || chunkBytes > MAX_CHUNK_BYTES
                    || chunkDigests.size() > MAX_CHUNKS
                    || Math.ceilDiv(bytes, chunkBytes) != chunkDigests.size()) {
                throw new IllegalArgumentException("Invalid bounded chunk plan");
            }
            validateDigest(digest);
            chunkDigests = List.copyOf(chunkDigests);
            chunkDigests.forEach(ChunkTransfer::validateDigest);
        }

        public String id() {
            var bytes = ByteBuffer.allocate(Integer.BYTES * 2 + Long.BYTES + (1 + chunkDigests.size()) * HASH_BYTES);
            bytes.putInt(ID_DOMAIN).putLong(this.bytes).putInt(chunkBytes).put(HEX.parseHex(digest));
            chunkDigests.forEach(hash -> bytes.put(HEX.parseHex(hash)));
            return HEX.formatHex(MutationCodec.blake3(bytes.array()));
        }

        int length(int index) {
            Objects.checkIndex(index, chunkDigests.size());
            return (int) Math.min(bytes - (long) index * chunkBytes, chunkBytes);
        }
    }

    public enum Receipt {
        FORCED_AND_STAGED, ALREADY_STAGED
    }

    private final Path directory;
    private final Plan plan;
    private final FileChannel lockChannel;
    private final FileLock lock;

    private ChunkTransfer(Path directory, Plan plan, FileChannel lockChannel, FileLock lock) {
        this.directory = directory;
        this.plan = plan;
        this.lockChannel = lockChannel;
        this.lock = lock;
    }

    public static ChunkTransfer open(Path root, Plan plan, long maxTransferBytes) throws IOException {
        if (maxTransferBytes < 0 || plan.bytes() > maxTransferBytes) {
            throw new IllegalArgumentException("Transfer exceeds local byte limit");
        }
        Path base = root.toAbsolutePath().normalize();
        validateDirectory(base);
        Path directory = base.resolve(plan.id());
        try {
            Files.createDirectory(directory);
        } catch (FileAlreadyExistsException existing) {
            // Validate the existing object before opening its lock.
        }
        validateDirectory(directory);
        Path lockFile = directory.resolve("transfer.lock");
        if (Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS)) {
            validateFile(lockFile, 0);
        }
        FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) {
                throw new IOException("Transfer already has a local writer");
            }
            return new ChunkTransfer(directory, plan, channel, lock);
        } catch (OverlappingFileLockException conflicting) {
            channel.close();
            throw new IOException("Transfer already has a local writer");
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }

    public synchronized Receipt accept(int index, byte[] payload) throws IOException {
        return accept(index, payload, () -> {});
    }

    synchronized Receipt accept(int index, byte[] payload, Runnable beforePublish) throws IOException {
        requireOpen();
        int length = plan.length(index);
        if (payload.length != length) {
            throw new IOException("Unexpected chunk size");
        }
        byte[] copy = payload.clone();
        String expected = plan.chunkDigests().get(index);
        if (!expected.equals(HEX.formatHex(MutationCodec.blake3(copy)))) {
            throw new IOException("Chunk content digest mismatch");
        }
        Path destination = chunk(index);
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            verify(destination, length, expected, new byte[BUFFER_BYTES], null, null);
            return Receipt.ALREADY_STAGED;
        }
        publish(destination, beforePublish, output -> output.write(copy));
        return Receipt.FORCED_AND_STAGED;
    }

    /** Reverify persisted chunks on demand before reporting them as resumable progress. */
    public synchronized List<Integer> verifiedChunks() throws IOException {
        requireOpen();
        byte[] buffer = new byte[BUFFER_BYTES];
        var indexes = new ArrayList<Integer>();
        for (int index = 0; index < plan.chunkDigests().size(); index++) {
            Path file = chunk(index);
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                verify(file, plan.length(index), plan.chunkDigests().get(index), buffer, null, null);
                indexes.add(index);
            }
        }
        return List.copyOf(indexes);
    }

    public synchronized Path stageArtifact() throws IOException {
        return stageArtifact(() -> {});
    }

    synchronized Path stageArtifact(Runnable beforePublish) throws IOException {
        requireOpen();
        Path staged = directory.resolve("artifact.staged");
        byte[] buffer = new byte[BUFFER_BYTES];
        if (Files.exists(staged, LinkOption.NOFOLLOW_LINKS)) {
            verify(staged, plan.bytes(), plan.digest(), buffer, null, null);
            return staged;
        }
        publish(staged, beforePublish, output -> {
            var artifact = new Blake3Digest();
            for (int index = 0; index < plan.chunkDigests().size(); index++) {
                verify(chunk(index), plan.length(index), plan.chunkDigests().get(index), buffer, output, artifact);
            }
            if (!finish(artifact).equals(plan.digest())) {
                throw new IOException("Assembled artifact differs from the planned digest");
            }
        });
        return staged;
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

    private void requireOpen() throws IOException {
        if (!lock.isValid()) {
            throw new IOException("Transfer is closed");
        }
        validateDirectory(directory);
        checkInterrupted();
    }

    private Path chunk(int index) {
        return directory.resolve("chunk-" + index);
    }

    private void publish(Path destination, Runnable beforePublish, Writer writer) throws IOException {
        // Exclusive custody permits replacing a pending write left by an interrupted process.
        Path pending = directory.resolve("write.part");
        Files.deleteIfExists(pending);
        try {
            try (var channel = FileChannel.open(pending, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                writer.write(Channels.newOutputStream(channel));
                channel.force(true);
            }
            beforePublish.run();
            checkInterrupted();
            Files.move(pending, destination, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private static void verify(Path file, long expectedBytes, String expectedHash, byte[] buffer,
                               OutputStream output, Blake3Digest combined) throws IOException {
        validateFile(file, expectedBytes);
        long remaining = expectedBytes;
        var digest = new Blake3Digest();
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            while (remaining > 0) {
                checkInterrupted();
                int read = input.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                if (read <= 0) {
                    throw new IOException("Incomplete staged transfer bytes");
                }
                digest.update(buffer, 0, read);
                if (output != null) {
                    output.write(buffer, 0, read);
                    combined.update(buffer, 0, read);
                }
                remaining -= read;
            }
            if (input.read() != -1) {
                throw new IOException("Staged transfer object exceeds its expected length");
            }
        }
        if (!finish(digest).equals(expectedHash)) {
            throw new IOException("Staged transfer object failed integrity verification");
        }
    }

    private static String finish(Blake3Digest digest) {
        byte[] hash = new byte[HASH_BYTES];
        digest.doFinal(hash, 0);
        return HEX.formatHex(hash);
    }

    private static void validateDirectory(Path directory) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || !directory.equals(directory.toRealPath())) {
            throw new IOException("Transfer staging directory is invalid");
        }
    }

    private static void validateFile(Path file, long bytes) throws IOException {
        var attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.size() != bytes || !file.equals(file.toRealPath())) {
            throw new IOException("Transfer object is not an eligible regular file");
        }
    }

    private static void validateDigest(String value) {
        if (value == null || !DIGEST.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid BLAKE3 identity");
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Transfer interrupted");
        }
    }

    @FunctionalInterface
    private interface Writer {
        void write(OutputStream output) throws IOException;
    }
}
