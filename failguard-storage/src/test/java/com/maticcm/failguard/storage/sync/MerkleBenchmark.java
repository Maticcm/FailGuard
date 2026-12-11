package com.maticcm.failguard.storage.sync;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;

/** Manual comparison probe using a sorted merge as the ordinary manifest baseline. */
public final class MerkleBenchmark {
    private static volatile Object result;

    private MerkleBenchmark() {
    }

    public static void main(String[] args) {
        var cache = args.length == 0 ? null : new LocalMerkleCache(Path.of(args[0]));
        for (int count : new int[] {1_000, 10_000, 100_000}) {
            run(count, false, cache);
            run(count, true, cache);
        }
    }

    private static void run(int count, boolean flat, LocalMerkleCache cache) {
        var membership = new TreeMap<ArtifactPath, DeploymentManifest.Artifact>();
        var original = ManifestMerkleIndexTest.artifact("0");
        var replacement = ManifestMerkleIndexTest.artifact("1");
        var changed = new ArrayList<ArtifactPath>();
        for (int i = 0; i < count; i++) {
            String prefix = flat ? "plugins/storage/"
                    : "plugins/storage/a" + (i / 1000) + "/b" + (i / 100) + "/";
            var path = new ArtifactPath(prefix + "file" + i + ".bin");
            membership.put(path, original);
            if (i % (count / 10) == 0) {
                changed.add(path);
            }
        }
        var first = ManifestMerkleIndexTest.create(membership, null);
        changed.forEach(path -> membership.put(path, replacement));
        var second = ManifestMerkleIndexTest.create(membership, first);
        var delta = new TreeMap<ArtifactPath, DeploymentManifest.Entry>();
        changed.forEach(path -> delta.put(path, second.entries().get(path)));
        var left = ManifestMerkleIndex.build(first);
        var right = ManifestMerkleIndex.build(second);
        if (!linear(first, second).equals(left.differences(right))
                || !right.rootDigest().equals(left.update(delta).rootDigest())) {
            throw new IllegalStateException("Merkle comparison or incremental update disagrees with baseline");
        }

        double build = micros(() -> ManifestMerkleIndex.build(first), 1);
        double update = micros(() -> left.update(delta), 5);
        double compare = micros(() -> left.differences(right), 200);
        double linear = micros(() -> linear(first, second), 20);
        System.out.printf(Locale.ROOT,
                "%d %s build_us=%.2f update_us=%.2f compare_us=%.2f linear_us=%.2f%n",
                count, flat ? "flat" : "nested", build, update, compare, linear);
        if (cache != null) {
            var restored = open(cache, first);
            if (!left.rootDigest().equals(restored.rootDigest())) {
                throw new IllegalStateException("Cached Merkle root differs from clean build");
            }
            double reload = micros(() -> open(cache, first), 1);
            System.out.printf(Locale.ROOT, "%d %s cached_open_us=%.2f%n", count, flat ? "flat" : "nested", reload);
        }
    }

    private static ManifestMerkleIndex open(LocalMerkleCache cache, DeploymentManifest manifest) {
        try {
            return cache.open(manifest);
        } catch (java.io.IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static double micros(Supplier<?> work, int repetitions) {
        var samples = new long[7];
        for (int i = 0; i < samples.length + 2; i++) {
            long start = System.nanoTime();
            for (int j = 0; j < repetitions; j++) {
                result = work.get();
            }
            if (i >= 2) {
                samples[i - 2] = System.nanoTime() - start;
            }
        }
        Arrays.sort(samples);
        return (double) samples[samples.length / 2] / repetitions / 1000;
    }

    private static List<ArtifactPath> linear(DeploymentManifest left, DeploymentManifest right) {
        var difference = new ArrayList<ArtifactPath>();
        var a = left.entries().entrySet().iterator();
        var b = right.entries().entrySet().iterator();
        Map.Entry<ArtifactPath, DeploymentManifest.Entry> earlier = a.hasNext() ? a.next() : null;
        Map.Entry<ArtifactPath, DeploymentManifest.Entry> later = b.hasNext() ? b.next() : null;
        while (earlier != null || later != null) {
            int order = earlier == null ? 1 : later == null ? -1 : earlier.getKey().compareTo(later.getKey());
            if (order < 0) {
                difference.add(earlier.getKey());
                earlier = a.hasNext() ? a.next() : null;
            } else if (order > 0) {
                difference.add(later.getKey());
                later = b.hasNext() ? b.next() : null;
            } else {
                if (!earlier.getValue().equals(later.getValue())) {
                    difference.add(earlier.getKey());
                }
                earlier = a.hasNext() ? a.next() : null;
                later = b.hasNext() ? b.next() : null;
            }
        }
        return difference;
    }
}
