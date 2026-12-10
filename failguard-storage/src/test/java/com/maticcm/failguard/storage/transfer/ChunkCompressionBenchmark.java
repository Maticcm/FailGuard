package com.maticcm.failguard.storage.transfer;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.zip.DeflaterOutputStream;

public final class ChunkCompressionBenchmark {
    private static volatile byte[] observed;

    private ChunkCompressionBenchmark() {
    }

    public static void main(String[] args) throws Exception {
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
        var codecs = Set.of(ChunkCompression.Codec.RAW, ChunkCompression.Codec.ZLIB);
        var limits = new ChunkCompression.Limits(2 * 1024 * 1024, 512, 64, level);
        var encode = new long[7];
        var decode = new long[7];
        int encoded = 0;
        ChunkCompression.Codec codec = null;
        for (int iteration = 0; iteration < 10; iteration++) {
            long start = System.nanoTime();
            var value = ChunkCompression.encode(input, hint, codecs, limits);
            long middle = System.nanoTime();
            byte[] payload = value.payload();
            long decodeStart = System.nanoTime();
            observed = ChunkCompression.decode(value.codec(), input.length, payload, codecs, limits);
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
}
