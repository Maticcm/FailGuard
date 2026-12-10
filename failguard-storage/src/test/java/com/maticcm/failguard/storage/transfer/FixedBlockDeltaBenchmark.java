package com.maticcm.failguard.storage.transfer;

import java.io.ByteArrayOutputStream;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;
import java.util.zip.GZIPOutputStream;

/** Manual, seeded comparison for fixed blocks against complete extent transfer. */
public final class FixedBlockDeltaBenchmark {
    private static volatile byte[] observed;

    private FixedBlockDeltaBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        byte[] base = new byte[1024 * 1024];
        new Random(4902).nextBytes(base);
        byte[] changed = base.clone();
        for (int offset = 2048; offset < changed.length; offset += changed.length / 4) {
            Arrays.fill(changed, offset, offset + 32, (byte) 0);
        }
        byte[] shifted = new byte[base.length + 1];
        System.arraycopy(base, 0, shifted, 1, base.length);

        byte[] gzipBase = compressed(base);
        byte[] gzipChanged = compressed(changed);
        for (boolean rolling : new boolean[] {false, true}) {
            run("four aligned edits", base, changed, rolling);
            run("one-byte insertion", base, shifted, rolling);
            run("gzip of the same four edits", gzipBase, gzipChanged, rolling);
        }
    }

    private static void run(String name, byte[] base, byte[] target, boolean rolling) throws Exception {
        var meter = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        var generation = new long[7];
        var application = new long[7];
        var cpu = new long[7];
        var bytesAllocated = new long[7];
        long transferred = target.length;
        boolean usedDelta = false;
        for (int i = 0; i < 10; i++) {
            long allocationStart = meter.getCurrentThreadAllocatedBytes();
            long cpuStart = meter.getCurrentThreadCpuTime();
            long start = System.nanoTime();
            var delta = rolling ? RollingDelta.plan(base, target, 4096, 1024)
                    : FixedBlockDelta.plan(base, target, 4096, 1024);
            long midpoint = System.nanoTime();
            if (delta.isPresent()) {
                observed = FixedBlockDelta.apply(base, delta.get(), target.length);
                transferred = delta.get().estimatedBytes();
                usedDelta = true;
            } else {
                observed = target.clone();
            }
            long finish = System.nanoTime();
            long cpuElapsed = meter.getCurrentThreadCpuTime() - cpuStart;
            long allocated = meter.getCurrentThreadAllocatedBytes() - allocationStart;
            if (!Arrays.equals(target, observed)) {
                throw new IllegalStateException("Delta result differed from independent fixture");
            }
            if (i >= 3) {
                generation[i - 3] = midpoint - start;
                application[i - 3] = finish - midpoint;
                cpu[i - 3] = cpuElapsed;
                bytesAllocated[i - 3] = allocated;
            }
        }
        Arrays.sort(generation);
        Arrays.sort(application);
        Arrays.sort(cpu);
        Arrays.sort(bytesAllocated);
        System.out.printf(Locale.ROOT,
                "%s %s target=%d estimated_bytes=%d mode=%s generate_ms=%.3f apply_ms=%.3f cpu_ms=%.3f allocated_bytes=%d%n",
                rolling ? "rolling" : "fixed", name, target.length, transferred, usedDelta ? "delta" : "full",
                generation[3] / 1e6, application[3] / 1e6, cpu[3] / 1e6, bytesAllocated[3]);
    }

    private static byte[] compressed(byte[] bytes) throws Exception {
        var storage = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(storage)) {
            gzip.write(bytes);
        }
        return storage.toByteArray();
    }
}
