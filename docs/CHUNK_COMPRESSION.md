# Chunk compression experiment

The storage module has a bounded local codec for raw bytes and JDK zlib. Raw bytes are the compatibility baseline. The caller supplies peer capabilities and limits. A peer can receive zlib only when both sides allow it. Configurable compression levels, minimum savings and a known-compressed bypass limit wasted work. Each encoded payload belongs in an authenticated, size-limited enclosing frame and still requires the expected BLAKE3 content verification.

The decoder checks the fixed input and output limits and the permitted expansion ratio before allocating output. It requires exact decoded length, a completed zlib stream and no trailing data. Tests cover invalid checksums, truncation, oversized claims, unsupported capabilities, ratio violations and interruption. The JDK provides the codec without a separate executable or dependency.

Zstandard remains a candidate. Aircompressor provides a Java implementation alongside native paths. The current Java implementation uses `sun.misc.Unsafe` and assumes a little-endian platform. Native JNI packages are a separate alternative to evaluate, subject to qualification and distribution review. This experiment evaluates JDK zlib and adds no Zstandard dependency. [Aircompressor](https://github.com/airlift/aircompressor) · [zstd-jni](https://github.com/luben/zstd-jni)

## Verification and synthetic benchmark

```bash
./gradlew --no-daemon :failguard-storage:test --warning-mode fail
java -Xms64m -Xmx128m -cp failguard-storage/build/classes/java/main:failguard-storage/build/classes/java/test com.maticcm.failguard.storage.transfer.ChunkCompressionBenchmark
```

On Zorin OS 18.2 with JDK 25 and an i7-5500U, the four codec tests passed. The manual probe used three warmups and seven timed encode/decode samples. It measured wall time for seeded mixed, random and precompressed inputs. Each decoded output was compared byte for byte with the input.

| Fixture | Level | Wire bytes | Encode median | Decode median |
| --- | ---: | ---: | ---: | ---: |
| 1 MiB mixed | 1 | 531,672 | 16.158 ms | 3.122 ms |
| 1 MiB mixed | 3 | 531,669 | 16.208 ms | 2.890 ms |
| 1 MiB mixed | 6 | 531,475 | 20.755 ms | 2.869 ms |
| 1 MiB random | 3 | 1,048,576, raw fallback | 28.479 ms | 1.407 ms |
| 531,475-byte precompressed | 3 | 531,475, raw bypass | 0.091 ms | 0.089 ms |

The mixed fixture shrank by about 49%. Compression attempts on random bytes cost time without shrinking the transfer. Real region and JAR corpora, platform fallback, authenticated negotiation and limits shared with mandatory replication still need qualification.
