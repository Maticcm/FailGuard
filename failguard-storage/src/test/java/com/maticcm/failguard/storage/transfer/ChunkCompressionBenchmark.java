package com.maticcm.failguard.storage.transfer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.zip.DeflaterOutputStream;

public final class ChunkCompressionBenchmark {
    private static final int FILE_CHUNK_BYTES = 64 * 1024;
    private static final Set<ChunkCompression.Codec> CODECS =
            Set.of(ChunkCompression.Codec.RAW, ChunkCompression.Codec.ZLIB);
    private static volatile byte[] observed;

    private ChunkCompressionBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            for (String file : args) {
                for (int level : new int[] {1, 3, 6}) {
                    runFile(Path.of(file), level, ChunkCompression.ContentHint.COMPRESSIBLE_OR_UNKNOWN);
                }
                runFile(Path.of(file), 3, ChunkCompression.ContentHint.ALREADY_COMPRESSED);
            }
            return;
        }
        byte[] random = new byte[1024 * 1024];
        new Random(4902).nextBytes(random);
        byte[] mixed = random.clone();
        for (int i = 1; i < 64; i += 2) {
            System.arraycopy(random, (i - 1) * 16384, mixed, i * 16384, 16384);
        }
        var storage = new ByteArrayOutputStream();
        try (var zlib = new DeflaterOutputStream(storage)) {
            zlib.write(mixed);
        }
        for (int level : new int[] {1, 3, 6}) {
            run("mixed", mixed, level, ChunkCompression.ContentHint.COMPRESSIBLE_OR_UNKNOWN);
            run("random", random, level, ChunkCompression.ContentHint.COMPRESSIBLE_OR_UNKNOWN);
            run("precompressed", storage.toByteArray(), level, ChunkCompression.ContentHint.ALREADY_COMPRESSED);
        }
    }

    private static void run(String name, byte[] input, int level, ChunkCompression.ContentHint hint) throws Exception {
        var limits = new ChunkCompression.Limits(2 * 1024 * 1024, 512, 64, level);
        var encode = new long[7];
        var decode = new long[7];
        int encoded = 0;
        ChunkCompression.Codec codec = null;
        for (int iteration = 0; iteration < 10; iteration++) {
            long start = System.nanoTime();
            var value = ChunkCompression.encode(input, hint, CODECS, limits);
            long middle = System.nanoTime();
            byte[] payload = value.payload();
            long decodeStart = System.nanoTime();
            observed = ChunkCompression.decode(value.codec(), input.length, payload, CODECS, limits);
            long end = System.nanoTime();
            if (!Arrays.equals(input, observed)) {
                throw new IllegalStateException("Codec round trip mismatch");
            }
            encoded = payload.length;
            codec = value.codec();
            if (iteration >= 3) {
                encode[iteration - 3] = middle - start;
                decode[iteration - 3] = end - decodeStart;
            }
        }
        Arrays.sort(encode);
        Arrays.sort(decode);
        System.out.printf(Locale.ROOT, "%s level=%d codec=%s before=%d encoded=%d encode_ms=%.3f decode_ms=%.3f%n",
                name, level, codec, input.length, encoded, encode[3] / 1e6, decode[3] / 1e6);
    }

    private static void runFile(Path file, int level, ChunkCompression.ContentHint hint) throws IOException {
        var limits = new ChunkCompression.Limits(FILE_CHUNK_BYTES, 512, 64, level);
        var stopwatch = ManagementFactory.getThreadMXBean();
        if (!stopwatch.isCurrentThreadCpuTimeSupported()) {
            throw new IllegalStateException("The file benchmark requires per-thread CPU time");
        }
        stopwatch.setThreadCpuTimeEnabled(true);
        long[] encodeCpu = new long[7];
        long[] decodeCpu = new long[7];
        long before = 0;
        long encoded = 0;
        int compressed = 0;
        for (int iteration = 0; iteration < 10; iteration++) {
            before = 0;
            encoded = 0;
            compressed = 0;
            long encode = 0;
            long decode = 0;
            try (var source = Files.newInputStream(file)) {
                byte[] input;
                while ((input = source.readNBytes(FILE_CHUNK_BYTES)).length > 0) {
                    long start = stopwatch.getCurrentThreadCpuTime();
                    var frame = ChunkCompression.encode(input, hint, CODECS, limits);
                    encode += stopwatch.getCurrentThreadCpuTime() - start;
                    byte[] payload = frame.payload();
                    start = stopwatch.getCurrentThreadCpuTime();
                    observed = ChunkCompression.decode(frame.codec(), input.length, payload, CODECS, limits);
                    decode += stopwatch.getCurrentThreadCpuTime() - start;
                    if (!Arrays.equals(input, observed)) {
                        throw new IOException("File codec round trip mismatch");
                    }
                    before += input.length;
                    encoded += payload.length;
                    if (frame.codec() == ChunkCompression.Codec.ZLIB) {
                        compressed++;
                    }
                }
            }
            if (iteration >= 3) {
                encodeCpu[iteration - 3] = encode;
                decodeCpu[iteration - 3] = decode;
            }
        }
        Arrays.sort(encodeCpu);
        Arrays.sort(decodeCpu);
        System.out.printf(Locale.ROOT,
                "%s level=%d hint=%s before=%d encoded=%d zlib_chunks=%d encode_cpu_ms=%.3f decode_cpu_ms=%.3f%n",
                file.getFileName(), level, hint, before, encoded, compressed, encodeCpu[3] / 1e6, decodeCpu[3] / 1e6);
    }
}
