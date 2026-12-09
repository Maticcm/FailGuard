package com.maticcm.failguard.storage;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;

/** Small, single-host baseline. Use a fresh path on the filesystem being measured. */
public final class JournalBenchmark {
    private static final UUID STREAM = new UUID(0, 4);
    private static final int WARMUP = 200;
    private static final int SAMPLES = 1000;
    private static final int PAYLOAD_BYTES = 4096;

    private JournalBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        Path path = Path.of(args[0]);
        Files.createFile(path);
        byte[] payload = new byte[PAYLOAD_BYTES];
        new java.util.Random(27).nextBytes(payload);
        long[] codec = new long[SAMPLES];
        long[] prepare = new long[SAMPLES];
        long[] decision = new long[SAMPLES];
        long encodedAllocated = 0;
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        try (var journal = TickJournal.open(path, STREAM, TickJournal.DEFAULT_LIMIT)) {
            journal.adoptEpoch(1);
            for (int tick = 1; tick <= WARMUP + SAMPLES; tick++) {
                var mutation = new TickMutation(STREAM, new UUID(0, tick), 1, tick, tick - 1, payload);
                long beforeAllocate = bean.getCurrentThreadAllocatedBytes();
                long start = System.nanoTime();
                byte[] encoded = MutationCodec.encode(mutation);
                byte[] digest = MutationCodec.blake3(encoded);
                TickMutation decoded = MutationCodec.decode(encoded);
                long codecNanos = System.nanoTime() - start;
                long allocated = bean.getCurrentThreadAllocatedBytes() - beforeAllocate;
                if (!decoded.equals(mutation) || digest.length != 32) {
                    throw new IllegalStateException("Codec benchmark result diverged");
                }
                start = System.nanoTime();
                journal.prepare(mutation);
                long prepareNanos = System.nanoTime() - start;
                start = System.nanoTime();
                journal.recordDecision(1, mutation.operation(), TickJournal.State.COMMITTED);
                long decisionNanos = System.nanoTime() - start;
                if (tick > WARMUP) {
                    int index = tick - WARMUP - 1;
                    codec[index] = codecNanos;
                    prepare[index] = prepareNanos;
                    decision[index] = decisionNanos;
                    encodedAllocated += allocated;
                }
            }
        }
        System.out.printf("samples=%d warmup=%d payloadBytes=%d journalBytes=%d codecAllocatedBytesMean=%d%n",
                SAMPLES, WARMUP, PAYLOAD_BYTES, Files.size(path), encodedAllocated / SAMPLES);
        print("codec+hash", codec);
        print("forced prepare", prepare);
        print("forced decision", decision);
    }

    private static void print(String label, long[] samples) {
        Arrays.sort(samples);
        System.out.printf("%s microseconds p50=%.3f p95=%.3f p99=%.3f%n", label,
                percentile(samples, 0.50), percentile(samples, 0.95), percentile(samples, 0.99));
    }

    private static double percentile(long[] samples, double quantile) {
        return samples[(int) Math.ceil(samples.length * quantile) - 1] / 1000.0;
    }
}
