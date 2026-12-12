package com.maticcm.failguard.storage.sync;

import com.maticcm.failguard.storage.fs.LocalCustody;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.bouncycastle.crypto.digests.Blake3Digest;

/** Builds or verifies detached deployment trees under a private staging root. */
public final class DeploymentStaging {
    private static final String PENDING_PREFIX = ".deployment-";
    private static final Pattern PENDING_DIRECTORY = Pattern.compile(
            "\\.deployment-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final int DIGEST_BYTES = 32;

    @FunctionalInterface
    public interface ContentSource {
        InputStream open(ArtifactPath path, DeploymentManifest.Artifact artifact) throws IOException;
    }

    /** Storage evidence for a specific staging invocation. Filesystem directory persistence is unqualified. */
    public enum Durability {
        VERIFIED_ONLY, FILES_FORCED_AND_ATOMICALLY_PUBLISHED, FORCED_FILES_WITH_ATOMIC_PUBLICATION_RECORD
    }

    /** Evidence for detached bytes. The serving coordinator must independently decide activation. */
    public record Staged(String manifestId, Path directory, Map<ArtifactPath, DeploymentManifest.Artifact> members,
                         long bytes, Durability durability) {
        public Staged {
            members = Map.copyOf(members);
        }

        public int files() {
            return members.size();
        }
    }

    private record Layout(Set<Path> directories, int files, long bytes) {
    }

    /** Exclusive custody for the published deployment held by a detached replica in this root. */
    final class ReplicaPin implements AutoCloseable {
        private final DeploymentManifest manifest;
        private final LocalCustody custody;

        private ReplicaPin(DeploymentManifest manifest, LocalCustody custody) {
            this.manifest = manifest;
            this.custody = custody;
        }

        synchronized Staged verify() throws IOException {
            if (!custody.isValid()) {
                throw new IOException("Replica deployment custody is closed");
            }
            return DeploymentStaging.this.verify(manifest);
        }

        synchronized void establishPublication() throws IOException {
            Staged staged = verify();
            if (Files.exists(publicationRecord(), LinkOption.NOFOLLOW_LINKS)) {
                verifyPublicationRecord();
                return;
            }
            for (ArtifactPath artifact : staged.members().keySet()) {
                checkInterrupted();
                Path file = resolve(staged.directory(), artifact);
                try (var channel = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    channel.force(true);
                }
            }
            Path pending = root.resolve(".replica-publication.part");
            Files.deleteIfExists(pending);
            try {
                var bytes = ByteBuffer.wrap(publicationBytes());
                try (var channel = FileChannel.open(pending, StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    while (bytes.hasRemaining()) {
                        channel.write(bytes);
                    }
                    channel.force(true);
                }
                checkInterrupted();
                Files.move(pending, publicationRecord(), StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(pending);
            }
            verifyPublication();
        }

        synchronized void verifyPublication() throws IOException {
            verify();
            verifyPublicationRecord();
        }

        private void verifyPublicationRecord() throws IOException {
            Path record = publicationRecord();
            byte[] expected = publicationBytes();
            if (!Files.isRegularFile(record, LinkOption.NOFOLLOW_LINKS)
                    || !record.equals(record.toRealPath()) || Files.size(record) != expected.length) {
                throw new IOException("Invalid replica deployment publication record");
            }
            try (var input = Files.newInputStream(record, LinkOption.NOFOLLOW_LINKS)) {
                if (!Arrays.equals(expected, input.readNBytes(expected.length + 1))) {
                    throw new IOException("Replica deployment publication record differs from its manifest");
                }
            }
        }

        private Path publicationRecord() {
            return root.resolve(".replica-publication-" + manifest.id());
        }

        private byte[] publicationBytes() {
            return ("FailGuard local replica deployment publication v1\n" + manifest.id() + "\n")
                    .getBytes(StandardCharsets.US_ASCII);
        }

        @Override
        public synchronized void close() throws IOException {
            custody.close();
        }
    }

    private final Path root;
    private final InventoryPolicy policy;
    private final long maxBytes;
    private final int maxObjects;

    public DeploymentStaging(Path directory, InventoryPolicy policy, long maxBytes, int maxObjects) throws IOException {
        if (maxBytes < 0 || maxObjects < 1) {
            throw new IllegalArgumentException("Invalid deployment staging limits");
        }
        this.root = directory.toAbsolutePath().normalize();
        this.policy = Objects.requireNonNull(policy);
        this.maxBytes = maxBytes;
        this.maxObjects = maxObjects;
        requireDirectory(root);
    }

    public Staged stage(DeploymentManifest manifest, ContentSource source) throws IOException {
        return stage(manifest, source, () -> {});
    }

    Staged stage(DeploymentManifest manifest, ContentSource source, Runnable beforePublish) throws IOException {
        try (var custody = acquire()) {
            return stageOwned(manifest, source, beforePublish);
        }
    }

    private Staged stageOwned(DeploymentManifest manifest, ContentSource source, Runnable beforePublish)
            throws IOException {
        Layout layout = plan(manifest);
        Path destination = root.resolve(manifest.id());
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            return verify(manifest, destination, layout);
        }
        Path working = Files.createDirectory(root.resolve(PENDING_PREFIX + UUID.randomUUID()));
        try {
            byte[] buffer = new byte[BUFFER_BYTES];
            for (var item : manifest.entries().entrySet()) {
                checkInterrupted();
                if (item.getValue().deleted()) {
                    continue;
                }
                DeploymentManifest.Artifact artifact = item.getValue().artifact();
                Path file = resolve(working, item.getKey());
                Files.createDirectories(file.getParent());
                try (var input = source.open(item.getKey(), artifact);
                        var output = FileChannel.open(file, StandardOpenOption.CREATE_NEW,
                                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    copyVerified(input, output, artifact, buffer);
                    output.force(true);
                }
            }
            var checked = verify(manifest, working, layout);
            beforePublish.run();
            checkInterrupted();
            try {
                Files.move(working, destination, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException publication) {
                if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                    return verify(manifest, destination, layout);
                }
                throw publication;
            }
            return new Staged(manifest.id(), destination, checked.members(), checked.bytes(),
                    Durability.FILES_FORCED_AND_ATOMICALLY_PUBLISHED);
        } finally {
            if (Files.exists(working, LinkOption.NOFOLLOW_LINKS)) {
                deleteTemporaryTree(working);
            }
        }
    }

    /** Remove incomplete trees only while no deployment publisher holds this private root. */
    public int cleanAbandoned(int entryLimit) throws IOException {
        if (entryLimit < 1 || entryLimit > 100_000) {
            throw new IllegalArgumentException("Invalid abandoned staging cleanup limit");
        }
        try (var custody = acquire(); var listing = Files.newDirectoryStream(root)) {
            var deletions = new ArrayList<Path>();
            int roots = 0;
            int visited = 0;
            for (Path child : listing) {
                checkInterrupted();
                if (++visited + deletions.size() > entryLimit) {
                    throw new IOException("Abandoned staging cleanup entry limit exceeded");
                }
                if (PENDING_DIRECTORY.matcher(child.getFileName().toString()).matches()) {
                    requireDirectory(child);
                    collectAbandoned(child, entryLimit - visited, deletions);
                    roots++;
                }
            }
            for (Path path : deletions.reversed()) {
                checkInterrupted();
                Files.delete(path);
            }
            return roots;
        }
    }

    private void collectAbandoned(Path directory, int maxEntries, ArrayList<Path> entries) throws IOException {
        Files.walkFileTree(directory, new SimpleFileVisitor<>() {
            private void observe(Path path) throws IOException {
                checkInterrupted();
                if (entries.size() >= maxEntries) {
                    throw new IOException("Abandoned staging cleanup entry limit exceeded");
                }
                if (!path.equals(path.toRealPath())) {
                    throw new IOException("Abandoned staging path is redirected");
                }
                entries.add(path);
            }

            @Override
            public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) throws IOException {
                observe(path);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) throws IOException {
                if (!attributes.isRegularFile()) {
                    throw new IOException("Abandoned staging entry is not a regular file");
                }
                observe(path);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private LocalCustody acquire() throws IOException {
        return LocalCustody.acquire(root.resolve("deployment-staging.lock"));
    }

    ReplicaPin pinReplica(DeploymentManifest manifest) throws IOException {
        return new ReplicaPin(manifest, LocalCustody.acquire(root.resolve("replica-deployment.lock")));
    }

    public Staged verify(DeploymentManifest manifest) throws IOException {
        requireDirectory(root);
        return verify(manifest, root.resolve(manifest.id()), plan(manifest));
    }

    private Layout plan(DeploymentManifest manifest) throws IOException {
        var directories = new HashSet<Path>();
        int files = 0;
        long bytes = 0;
        for (var item : manifest.entries().entrySet()) {
            checkInterrupted();
            if (item.getValue().deleted()) {
                continue;
            }
            DeploymentManifest.Artifact artifact = item.getValue().artifact();
            var decision = policy.classify(item.getKey());
            if (decision.disposition() != InventoryPolicy.Disposition.OFFLINE_STAGING
                    || decision.category() != artifact.category()) {
                throw new IOException("Manifest artifact fails the local staging policy");
            }
            if (artifact.size() > maxBytes - bytes) {
                throw new IOException("Deployment exceeds staging byte limit");
            }
            bytes += artifact.size();
            files++;
            Path parent = resolve(root, item.getKey()).getParent();
            while (!parent.equals(root) && directories.add(root.relativize(parent))) {
                if ((long) files + directories.size() > maxObjects) {
                    throw new IOException("Deployment exceeds staging object limit");
                }
                parent = parent.getParent();
            }
            if ((long) files + directories.size() > maxObjects) {
                throw new IOException("Deployment exceeds staging object limit");
            }
        }
        return new Layout(Set.copyOf(directories), files, bytes);
    }

    private Staged verify(DeploymentManifest manifest, Path directory, Layout layout) throws IOException {
        requireDirectory(directory);
        class Verification extends SimpleFileVisitor<Path> {
            private final Map<ArtifactPath, DeploymentManifest.Artifact> members = new HashMap<>();

            @Override
            public FileVisitResult preVisitDirectory(Path subdirectory, BasicFileAttributes attributes) throws IOException {
                checkInterrupted();
                if ((!subdirectory.equals(directory) && !layout.directories().contains(directory.relativize(subdirectory)))
                        || !subdirectory.equals(subdirectory.toRealPath())) {
                    throw new IOException("Unexpected deployment staging directory");
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                checkInterrupted();
                ArtifactPath path;
                try {
                    path = ArtifactPath.fromRelative(directory.relativize(file));
                } catch (IllegalArgumentException invalid) {
                    throw new IOException("Unexpected deployment staging path");
                }
                DeploymentManifest.Entry entry = manifest.entries().get(path);
                if (!attributes.isRegularFile() || entry == null || entry.deleted()
                        || !file.equals(file.toRealPath())) {
                    throw new IOException("Unexpected deployment staging file");
                }
                var observation = StableFileHash.observe(directory, path, entry.artifact().size());
                if (observation.size() != entry.artifact().size() || !observation.digest().equals(entry.artifact().digest())) {
                    throw new IOException("Staged deployment integrity check failed");
                }
                if (members.put(path, entry.artifact()) != null) {
                    throw new IOException("Duplicate verified deployment member");
                }
                return FileVisitResult.CONTINUE;
            }
        }
        var verification = new Verification();
        Files.walkFileTree(directory, verification);
        if (verification.members.size() != layout.files()) {
            throw new IOException("Staged deployment is missing manifest members");
        }
        return new Staged(manifest.id(), directory, verification.members, layout.bytes(), Durability.VERIFIED_ONLY);
    }

    private static void copyVerified(InputStream input, FileChannel output, DeploymentManifest.Artifact artifact,
                                     byte[] buffer) throws IOException {
        var digest = new Blake3Digest();
        long remaining = artifact.size();
        while (remaining > 0) {
            checkInterrupted();
            int read = input.read(buffer, 0, (int) Math.min(remaining, buffer.length));
            if (read <= 0) {
                throw new IOException("Incomplete deployment artifact");
            }
            digest.update(buffer, 0, read);
            var written = ByteBuffer.wrap(buffer, 0, read);
            while (written.hasRemaining()) {
                output.write(written);
            }
            remaining -= read;
        }
        byte[] bytes = new byte[DIGEST_BYTES];
        digest.doFinal(bytes, 0);
        if (input.read() != -1 || !HexFormat.of().formatHex(bytes).equals(artifact.digest())) {
            throw new IOException("Deployment artifact differs from its manifest");
        }
    }

    private static Path resolve(Path directory, ArtifactPath path) {
        Path current = directory;
        for (String part : path.value().split("/")) {
            current = current.resolve(part);
        }
        return current;
    }

    private static void requireDirectory(Path directory) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || !directory.equals(directory.toRealPath())) {
            throw new IOException("Deployment staging must use a real private directory");
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Deployment staging interrupted");
        }
    }

    private static void deleteTemporaryTree(Path directory) throws IOException {
        Files.walkFileTree(directory, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path folder, IOException failure) throws IOException {
                if (failure != null) {
                    throw failure;
                }
                Files.delete(folder);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
