package com.maticcm.failguard.storage.sync;

import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.bouncycastle.crypto.digests.Blake3Digest;

/** Derived optimization cache for validated manifests in a private local directory. */
public final class LocalMerkleCache {
    private static final int MAGIC = 0x46474D49;
    private static final int VERSION = 1;
    private static final int DIGEST_BYTES = 32;
    private static final int HEADER_BYTES = Integer.BYTES * 3 + DIGEST_BYTES;
    private static final int MAX_NODES = 500_000;
    private static final int MAX_BYTES = HEADER_BYTES + (MAX_NODES + 1) * DIGEST_BYTES;
    private static final HexFormat HEX = HexFormat.of();
    private final Path directory;

    public LocalMerkleCache(Path directory) {
        this.directory = directory.toAbsolutePath().normalize();
    }

    public ManifestMerkleIndex open(DeploymentManifest manifest) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || !directory.equals(directory.toRealPath())) {
            throw new IOException("Merkle cache must use a real private directory");
        }
        Path file = directory.resolve(manifest.id() + ".fgmi");
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.equals(file.toRealPath())) {
                throw new IOException("Invalid Merkle cache object");
            }
            if (Files.size(file) <= MAX_BYTES) {
                byte[] raw;
                try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                    raw = input.readNBytes(MAX_BYTES + 1);
                }
                var existing = decode(manifest, raw);
                if (existing != null) {
                    return existing;
                }
            }
        }
        var rebuilt = ManifestMerkleIndex.build(manifest);
        if (rebuilt.nodeCount() <= MAX_NODES) {
            persist(manifest.id(), file, rebuilt);
        }
        return rebuilt;
    }

    private static ManifestMerkleIndex decode(DeploymentManifest manifest, byte[] raw) {
        if (raw.length < HEADER_BYTES + 2 * DIGEST_BYTES || raw.length > MAX_BYTES) {
            return null;
        }
        var buffer = ByteBuffer.wrap(raw);
        if (buffer.getInt() != MAGIC || buffer.getInt() != VERSION) {
            return null;
        }
        byte[] manifestId = new byte[DIGEST_BYTES];
        buffer.get(manifestId);
        int nodes = buffer.getInt();
        if (!manifest.id().equals(HEX.formatHex(manifestId)) || nodes < 1 || nodes > MAX_NODES
                || raw.length != HEADER_BYTES + (nodes + 1) * DIGEST_BYTES) {
            return null;
        }
        int end = raw.length - DIGEST_BYTES;
        byte[] expected = new byte[DIGEST_BYTES];
        buffer.get(end, expected);
        if (!MessageDigest.isEqual(expected, hash(raw, end))) {
            return null;
        }
        buffer.limit(end);
        try {
            return ManifestMerkleIndex.build(manifest, buffer);
        } catch (BufferUnderflowException | IllegalArgumentException invalid) {
            return null;
        }
    }

    private void persist(String manifestId, Path file, ManifestMerkleIndex index) throws IOException {
        int body = HEADER_BYTES + index.nodeCount() * DIGEST_BYTES;
        var bytes = ByteBuffer.allocate(body + DIGEST_BYTES);
        bytes.putInt(MAGIC).putInt(VERSION).put(HEX.parseHex(manifestId)).putInt(index.nodeCount());
        index.writeDigests(bytes);
        bytes.put(hash(bytes.array(), body)).flip();
        Path pending = Files.createTempFile(directory, ".merkle-", ".part");
        try {
            try (var channel = FileChannel.open(pending, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                while (bytes.hasRemaining()) {
                    channel.write(bytes);
                }
                channel.force(true);
            }
            Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private static byte[] hash(byte[] bytes, int length) {
        var hash = new Blake3Digest();
        hash.update(bytes, 0, length);
        byte[] digest = new byte[DIGEST_BYTES];
        hash.doFinal(digest, 0);
        return digest;
    }
}
