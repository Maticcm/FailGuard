package com.maticcm.failguard.storage.sync;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Bounded metadata scan of an operator-controlled root. The result is a reconciliation input. */
public final class FileInventory {
    public record Entry(ArtifactPath path, InventoryPolicy.Decision decision, long size, FileTime modified) {
    }

    private final InventoryPolicy policy;
    private final int maxEntries;
    private final int maxDepth;

    public FileInventory(InventoryPolicy policy, int maxEntries, int maxDepth) {
        this.policy = Objects.requireNonNull(policy);
        if (maxEntries < 1 || maxDepth < 1 || maxDepth > 128) {
            throw new IllegalArgumentException("Invalid inventory limits");
        }
        this.maxEntries = maxEntries;
        this.maxDepth = maxDepth;
    }

    public List<Entry> scan(Path directory) throws IOException {
        checkInterrupted();
        Path root = directory.toAbsolutePath().normalize();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !root.equals(root.toRealPath())) {
            throw new IOException("Inventory root must be a real directory");
        }
        var entries = new ArrayList<Entry>();
        var paths = new HashSet<String>();
        Files.walkFileTree(root, Set.of(), maxDepth + 1, new SimpleFileVisitor<>() {
            private ArtifactPath observe(Path file) throws IOException {
                checkInterrupted();
                Path relative = root.relativize(file);
                if (paths.size() == maxEntries || relative.getNameCount() > maxDepth) {
                    throw new IOException("Inventory scan limit exceeded");
                }
                ArtifactPath path;
                try {
                    path = ArtifactPath.fromRelative(relative);
                } catch (IllegalArgumentException invalid) {
                    throw new IOException("Inventory encountered a nonportable path", invalid);
                }
                if (!paths.add(path.portableKey())) {
                    throw new IOException("Inventory contains case-colliding paths");
                }
                return path;
            }

            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
                    throws IOException {
                if (!root.equals(directory)) {
                    observe(directory);
                }
                if (!directory.equals(directory.toRealPath())) {
                    throw new IOException("Inventory encountered a redirected directory");
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                ArtifactPath path = observe(file);
                boolean regular = attributes.isRegularFile() && !attributes.isSymbolicLink()
                        && file.equals(file.toRealPath());
                var decision = regular ? policy.classify(path) : new InventoryPolicy.Decision(
                        InventoryPolicy.Category.UNSUPPORTED_OBJECT, InventoryPolicy.Disposition.EXCLUDED);
                entries.add(new Entry(path, decision, regular ? attributes.size() : 0, attributes.lastModifiedTime()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException error) throws IOException {
                throw new IOException("Could not inspect an inventory entry");
            }
        });
        entries.sort(Comparator.comparing(Entry::path));
        checkInterrupted();
        return List.copyOf(entries);
    }

    static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("File inventory interrupted");
        }
    }
}
