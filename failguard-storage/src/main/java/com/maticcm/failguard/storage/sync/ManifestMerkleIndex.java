package com.maticcm.failguard.storage.sync;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;
import org.bouncycastle.crypto.digests.Blake3Digest;

/** Derived in-memory index for deployment membership. Construct from a validated manifest. */
public final class ManifestMerkleIndex {
    private static final HexFormat HEX = HexFormat.of();
    private final Node root;

    private ManifestMerkleIndex(Node root) {
        this.root = root;
    }

    public static ManifestMerkleIndex build(DeploymentManifest manifest) {
        return build(manifest, null);
    }

    static ManifestMerkleIndex build(DeploymentManifest manifest, ByteBuffer postorderDigests) {
        var builder = new Change();
        manifest.entries().forEach(builder::put);
        var index = new ManifestMerkleIndex(builder.apply(null, postorderDigests));
        if (postorderDigests != null && postorderDigests.hasRemaining()) {
            throw new IllegalArgumentException("Unexpected cached Merkle nodes");
        }
        return index;
    }

    int nodeCount() {
        return root.nodeCount;
    }

    void writeDigests(ByteBuffer out) {
        root.writeDigests(out);
    }

    /** Applies changes already checked against a validated manifest. Tombstones are entries. */
    public ManifestMerkleIndex update(Map<ArtifactPath, DeploymentManifest.Entry> changes) {
        if (changes.size() > DeploymentManifest.MAX_ENTRIES) {
            throw new IllegalArgumentException("Merkle update exceeds the manifest entry limit");
        }
        var builder = new Change();
        changes.forEach(builder::put);
        return new ManifestMerkleIndex(builder.apply(root, null));
    }

    public String rootDigest() {
        return HEX.formatHex(root.digest);
    }

    /** Returns the sorted paths whose manifest entries differ, including tombstones. */
    public List<ArtifactPath> differences(ManifestMerkleIndex other) {
        var paths = new ArrayList<ArtifactPath>();
        collectDifferences(root, other.root, new StringBuilder(), paths);
        Collections.sort(paths);
        return List.copyOf(paths);
    }

    private static void collectDifferences(Node left, Node right, StringBuilder prefix, List<ArtifactPath> paths) {
        if (left == right || (left != null && right != null && MessageDigest.isEqual(left.digest, right.digest))) {
            return;
        }
        var leftEntry = left == null ? null : left.entry;
        var rightEntry = right == null ? null : right.entry;
        if (!Objects.equals(leftEntry, rightEntry)) {
            paths.add(new ArtifactPath(prefix.toString()));
        }
        var leftChildren = left == null ? Collections.<String, Node>emptyNavigableMap() : left.children;
        var rightChildren = right == null ? Collections.<String, Node>emptyNavigableMap() : right.children;
        var leftIterator = leftChildren.entrySet().iterator();
        var rightIterator = rightChildren.entrySet().iterator();
        var a = leftIterator.hasNext() ? leftIterator.next() : null;
        var b = rightIterator.hasNext() ? rightIterator.next() : null;
        while (a != null || b != null) {
            int order = a == null ? 1 : b == null ? -1 : a.getKey().compareTo(b.getKey());
            int start = prefix.length();
            if (start > 0) {
                prefix.append('/');
            }
            if (order < 0) {
                prefix.append(a.getKey());
                collectDifferences(a.getValue(), null, prefix, paths);
                a = leftIterator.hasNext() ? leftIterator.next() : null;
            } else if (order > 0) {
                prefix.append(b.getKey());
                collectDifferences(null, b.getValue(), prefix, paths);
                b = rightIterator.hasNext() ? rightIterator.next() : null;
            } else {
                prefix.append(a.getKey());
                collectDifferences(a.getValue(), b.getValue(), prefix, paths);
                a = leftIterator.hasNext() ? leftIterator.next() : null;
                b = rightIterator.hasNext() ? rightIterator.next() : null;
            }
            prefix.setLength(start);
        }
    }

    private static final class Change {
        private DeploymentManifest.Entry entry;
        private final NavigableMap<String, Change> children = new TreeMap<>();

        void put(ArtifactPath path, DeploymentManifest.Entry entry) {
            var node = this;
            for (String part : path.value().split("/")) {
                node = node.children.computeIfAbsent(part, key -> new Change());
            }
            node.entry = Objects.requireNonNull(entry);
        }

        Node apply(Node previous, ByteBuffer cached) {
            var entries = previous == null ? new TreeMap<String, Node>() : new TreeMap<>(previous.children);
            children.forEach((name, child) -> entries.put(name, child.apply(entries.get(name), cached)));
            var current = entry == null && previous != null ? previous.entry : entry;
            return new Node(current, entries, cached);
        }
    }

    private static final class Node {
        private final DeploymentManifest.Entry entry;
        private final NavigableMap<String, Node> children;
        private final byte[] digest;
        private final int nodeCount;

        Node(DeploymentManifest.Entry entry, NavigableMap<String, Node> children, ByteBuffer cached) {
            this.entry = entry;
            this.children = Collections.unmodifiableNavigableMap(children);
            int count = 1;
            for (Node child : children.values()) {
                count += child.nodeCount;
            }
            this.nodeCount = count;
            if (cached == null) {
                this.digest = hashNode();
            } else {
                this.digest = new byte[32];
                cached.get(digest);
            }
        }

        private void writeDigests(ByteBuffer out) {
            for (Node child : children.values()) {
                child.writeDigests(out);
            }
            out.put(digest);
        }

        private byte[] hashNode() {
            var hash = new Blake3Digest();
            hash.update((byte) 1);
            ByteBuffer number = ByteBuffer.allocate(Long.BYTES);
            if (entry == null) {
                hash.update((byte) 0);
            } else {
                hash.update((byte) (entry.deleted() ? 1 : 2));
                updateNumber(hash, number.putLong(0, entry.revision()), Long.BYTES);
                if (!entry.deleted()) {
                    updateName(hash, number, entry.artifact().category().name());
                    byte[] content = HEX.parseHex(entry.artifact().digest());
                    hash.update(content, 0, content.length);
                    updateNumber(hash, number.putLong(0, entry.artifact().size()), Long.BYTES);
                }
            }
            updateNumber(hash, number.putInt(0, children.size()), Integer.BYTES);
            children.forEach((name, child) -> {
                updateName(hash, number, name);
                hash.update(child.digest, 0, child.digest.length);
            });
            byte[] result = new byte[32];
            hash.doFinal(result, 0);
            return result;
        }

        private static void updateName(Blake3Digest hash, ByteBuffer number, String name) {
            byte[] raw = name.getBytes(StandardCharsets.US_ASCII);
            updateNumber(hash, number.putInt(0, raw.length), Integer.BYTES);
            hash.update(raw, 0, raw.length);
        }

        private static void updateNumber(Blake3Digest hash, ByteBuffer number, int bytes) {
            hash.update(number.array(), 0, bytes);
        }
    }
}
