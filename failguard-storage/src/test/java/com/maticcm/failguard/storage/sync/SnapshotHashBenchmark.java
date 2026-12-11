package com.maticcm.failguard.storage.sync;

import com.sun.management.ThreadMXBean;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

/** Manual, warm-cache synthetic throughput probe. Supply an empty scratch directory. */
public final class SnapshotHashBenchmark {
    private static final long MIB = 1024 * 1024;

    private SnapshotHashBenchmark() {
    }

    public static void main(String[] args) throws IOException {
        Path directory = Path.of(args[0]);
        var path = new ArtifactPath("snapshot.bin");
        Path file = directory.resolve(path.value());
        var thread = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        var random = new Random(4902);
        byte[] data = new byte[(int) MIB];
        try (var output = Files.newOutputStream(Files.createFile(file))) {
            for (int i = 0; i < 128; i++) {
                random.nextBytes(data);
                output.write(data);
            }
        }
        try {
            for (int i = 0; i < 3; i++) {
                StableFileHash.observe(directory, path, 128 * MIB);
            }
            for (int i = 0; i < 5; i++) {
                long allocBefore = thread.getCurrentThreadAllocatedBytes();
                long cpuBefore = thread.getCurrentThreadCpuTime();
                long wallBefore = System.nanoTime();
                var observed = StableFileHash.observe(directory, path, 128 * MIB);
                long wall = System.nanoTime() - wallBefore;
                long cpu = thread.getCurrentThreadCpuTime() - cpuBefore;
                long alloc = thread.getCurrentThreadAllocatedBytes() - allocBefore;
                System.out.printf(java.util.Locale.ROOT,
                        "sample=%d size=%d MiB/s=%.2f cpu_ms=%.2f allocated_bytes=%d digest=%s%n",
                        i + 1, observed.size(), (double) observed.size() / MIB / (wall / 1e9), cpu / 1e6,
                        alloc, observed.digest());
            }
        } finally {
            Files.delete(file);
        }
    }
}
