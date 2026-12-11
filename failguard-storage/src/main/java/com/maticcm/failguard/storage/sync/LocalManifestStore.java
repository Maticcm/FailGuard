package com.maticcm.failguard.storage.sync;

import com.maticcm.failguard.storage.MutationCodec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HexFormat;
import java.util.Objects;

/** Local, worker-owned catalog inside a private directory with same-filesystem atomic moves. */
public final class LocalManifestStore implements ManifestStore {
    @FunctionalInterface
    interface Publisher {
        void move(Path pending, Path destination) throws IOException;
    }

    private final Path directory;
    private final Publisher publisher;

    public LocalManifestStore(Path directory) throws IOException {
        this(directory, (pending, destination) -> Files.move(pending, destination, StandardCopyOption.ATOMIC_MOVE));
    }

    LocalManifestStore(Path directory, Publisher publisher) throws IOException {
        this.directory = directory.toAbsolutePath().normalize();
        this.publisher = Objects.requireNonNull(publisher);
        validateDirectory();
    }

    @Override
    public void save(DeploymentManifest manifest) throws IOException {
        save(manifest, () -> {});
    }

    void save(DeploymentManifest manifest, Runnable beforePublish) throws IOException {
        validateDirectory();
        String id = manifest.id();
        Path destination = path(id);
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            load(id);
            return;
        }
        Path pending = Files.createTempFile(directory, ".fg-manifest-", ".part");
        try {
            try (var channel = FileChannel.open(pending, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer bytes = ByteBuffer.wrap(manifest.encode());
                while (bytes.hasRemaining()) {
                    channel.write(bytes);
                }
                channel.force(true);
            }
            beforePublish.run();
            try {
                publisher.move(pending, destination);
            } catch (FileAlreadyExistsException | AccessDeniedException publication) {
                try {
                    load(id);
                } catch (IOException verification) {
                    publication.addSuppressed(verification);
                    throw publication;
                }
            }
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    @Override
    public DeploymentManifest load(String id) throws IOException {
        validateDirectory();
        Path file = path(id);
        var attributes = Files.readAttributes(file, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.size() > DeploymentManifest.MAX_BYTES
                || !file.equals(file.toRealPath())) {
            throw new IOException("Invalid deployment manifest object");
        }
        byte[] raw;
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            raw = input.readNBytes(DeploymentManifest.MAX_BYTES + 1);
        }
        if (raw.length > DeploymentManifest.MAX_BYTES
                || !HexFormat.of().formatHex(MutationCodec.blake3(raw)).equals(id)) {
            throw new IOException("Deployment manifest integrity check failed");
        }
        return DeploymentManifest.decode(raw);
    }

    private Path path(String id) {
        DeploymentManifest.validateDigest(id);
        return directory.resolve(id + ".fgdm");
    }

    private void validateDirectory() throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || !directory.equals(directory.toRealPath())) {
            throw new IOException("Manifest catalog must be a real private directory");
        }
    }
}
