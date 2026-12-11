import io.airlift.compress.v3.zstd.ZstdJavaCompressor;
import io.airlift.compress.v3.zstd.ZstdJavaDecompressor;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

/** Optional bench for stock fixture bytes. The external codec is outside the product build. */
public final class ZstdCodecProbe {
    private static final int CHUNK_BYTES = 64 * 1024;

    public static void main(String[] args) throws IOException {
        if (args.length == 0) {
            throw new IllegalArgumentException("Supply offline fixture file paths");
        }
        for (String file : args) {
            benchmark(Path.of(file));
        }
    }

    private static void benchmark(Path file) throws IOException {
        var stopwatch = ManagementFactory.getThreadMXBean();
        if (!stopwatch.isCurrentThreadCpuTimeSupported()) {
            throw new IllegalStateException("The file benchmark requires per-thread CPU time");
        }
        stopwatch.setThreadCpuTimeEnabled(true);
        var compressor = new ZstdJavaCompressor();
        var decompressor = new ZstdJavaDecompressor();
        byte[] encoded = new byte[compressor.maxCompressedLength(CHUNK_BYTES)];
        long[] encodeCpu = new long[7];
        long[] decodeCpu = new long[7];
        long inputBytes = 0;
        long encodedBytes = 0;
        for (int iteration = 0; iteration < 10; iteration++) {
            inputBytes = 0;
            encodedBytes = 0;
            long encode = 0;
            long decode = 0;
            try (var source = Files.newInputStream(file)) {
                byte[] input;
                while ((input = source.readNBytes(CHUNK_BYTES)).length > 0) {
                    long start = stopwatch.getCurrentThreadCpuTime();
                    int length = compressor.compress(input, 0, input.length, encoded, 0, encoded.length);
                    encode += stopwatch.getCurrentThreadCpuTime() - start;
                    byte[] output = new byte[input.length];
                    start = stopwatch.getCurrentThreadCpuTime();
                    int size = decompressor.decompress(encoded, 0, length, output, 0, output.length);
                    decode += stopwatch.getCurrentThreadCpuTime() - start;
                    if (size != input.length || !Arrays.equals(input, output)) {
                        throw new IOException("Zstandard probe round trip mismatch");
                    }
                    inputBytes += input.length;
                    encodedBytes += length;
                }
            }
            if (iteration >= 3) {
                encodeCpu[iteration - 3] = encode;
                decodeCpu[iteration - 3] = decode;
            }
        }
        Arrays.sort(encodeCpu);
        Arrays.sort(decodeCpu);
        System.out.printf(Locale.ROOT, "%s before=%d encoded=%d encode_cpu_ms=%.3f decode_cpu_ms=%.3f%n",
                file.getFileName(), inputBytes, encodedBytes, encodeCpu[3] / 1e6, decodeCpu[3] / 1e6);
    }
}
