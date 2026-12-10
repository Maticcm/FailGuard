package com.maticcm.failguard.storage.sync;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Objects;
import org.bouncycastle.crypto.digests.Blake3Digest;

/** Blocking content verification for a private snapshot whose namespace is controlled by its caller. */
public final class StableFileHash {
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final int DIGEST_BYTES = 32;

    public record Observation(String digest, long size, FileTime modified) {
    }

    private StableFileHash() {
    }

    public static Observation observe(Path snapshotRoot, ArtifactPath path, long maxBytes) throws IOException {
        if (maxBytes < 0) {
            throw new IllegalArgumentException("Invalid snapshot file size limit");
        }
        Path file = resolve(snapshotRoot, path);
        var before = attributes(file);
        if (!before.isRegularFile() || !file.equals(file.toRealPath()) || before.size() > maxBytes) {
            throw new IOException("Snapshot entry is not an eligible regular file");
        }
        String digest;
        try (var channel = Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            digest = readTwice(channel, before.size());
        }
        var after = attributes(file);
        if (!after.isRegularFile() || !file.equals(file.toRealPath()) || before.size() != after.size()
                || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !before.creationTime().equals(after.creationTime())
                || !Objects.equals(before.fileKey(), after.fileKey())) {
            throw new IOException("Snapshot entry changed during hashing");
        }
        return new Observation(digest, after.size(), after.lastModifiedTime());
    }

    static Path resolve(Path snapshotRoot, ArtifactPath path) throws IOException {
        Path file = requireRoot(snapshotRoot);
        String[] parts = path.value().split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            file = file.resolve(parts[i]);
            if (!Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS) || !file.equals(file.toRealPath())) {
                throw new IOException("Snapshot path traverses an invalid directory");
            }
        }
        return file.resolve(parts[parts.length - 1]);
    }

    static boolean lacksRegularFile(Path snapshotRoot, ArtifactPath path) throws IOException {
        Path current = requireRoot(snapshotRoot);
        String[] parts = path.value().split("/");
        for (int i = 0; i < parts.length; i++) {
            current = current.resolve(parts[i]);
            if (Files.notExists(current, LinkOption.NOFOLLOW_LINKS)) {
                return true;
            }
            var attributes = attributes(current);
            if ((!attributes.isDirectory() && !attributes.isRegularFile()) || !current.equals(current.toRealPath())) {
                throw new IOException("Snapshot retirement path is redirected or unsupported");
            }
            boolean last = i == parts.length - 1;
            if (attributes.isRegularFile() || last) {
                return attributes.isDirectory() || !last;
            }
        }
        throw new IllegalStateException("Artifact path has no components");
    }

    private static Path requireRoot(Path snapshotRoot) throws IOException {
        Path root = snapshotRoot.toAbsolutePath().normalize();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !root.equals(root.toRealPath())) {
            throw new IOException("Snapshot root must be a real directory");
        }
        return root;
    }

    static String readTwice(SeekableByteChannel channel, long expectedBytes) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(BUFFER_BYTES);
        byte[] first = readDigest(channel, buffer, expectedBytes);
        channel.position(0);
        byte[] second = readDigest(channel, buffer, expectedBytes);
        if (!MessageDigest.isEqual(first, second)) {
            throw new IOException("Snapshot entry changed during hashing");
        }
        return HexFormat.of().formatHex(first);
    }

    private static byte[] readDigest(SeekableByteChannel channel, ByteBuffer buffer, long expectedBytes)
            throws IOException {
        var digest = new Blake3Digest();
        long remaining = expectedBytes;
        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("Snapshot hashing interrupted");
            }
            int read = channel.read(buffer);
            if (read < 0) {
                break;
            }
            if (read == 0 || read > remaining) {
                throw new IOException("Snapshot entry changed length or could not be read");
            }
            digest.update(buffer.array(), 0, read);
            remaining -= read;
            buffer.clear();
        }
        if (remaining != 0) {
            throw new IOException("Snapshot entry changed length");
        }
        byte[] hash = new byte[DIGEST_BYTES];
        digest.doFinal(hash, 0);
        return hash;
    }

    private static BasicFileAttributes attributes(Path file) throws IOException {
        return Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }
}
