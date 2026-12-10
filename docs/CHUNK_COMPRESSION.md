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

The mixed fixture shrank by about 49%. Compression attempts on random bytes cost time without shrinking the transfer. Platform fallback, authenticated negotiation and worker limits shared with mandatory replication still need qualification.

## Offline stock Paper measurement

The pinned Paper 26.3 build 273 withdrawal fixture produced a stopped flat world with seed 9150. The sample used one Overworld region, gzip-compressed `level.dat`, Paper's generated global YAML and the native test-plugin JAR. Each run encoded independent 64 KiB pieces. After three warmups, the probes collected seven per-thread CPU samples. Every decoded piece was compared with the source bytes. CPU time excludes file reads and most buffer copies outside the codec entry points.

```bash
python3 tools/paper-integration.py --accept-minecraft-eula --direction withdrawal --output build/codec-fixture
fixture=(build/codec-fixture/paper-*/withdrawal)
files=("${fixture[0]}/world/dimensions/minecraft/overworld/region/r.0.0.mca"
       "${fixture[0]}/world/level.dat" "${fixture[0]}/config/paper-global.yml"
       "${fixture[0]}/plugins/FailGuard-NativeTransferProbe-0.1.0-SNAPSHOT.jar")
./gradlew --no-daemon :failguard-storage:test --warning-mode fail
java -Xms64m -Xmx128m -cp failguard-storage/build/classes/java/main:failguard-storage/build/classes/java/test com.maticcm.failguard.storage.transfer.ChunkCompressionBenchmark "${files[@]}"
java -Xms64m -Xmx128m -cp /path/to/aircompressor-v3-3.17.jar tools/benchmarks/ZstdCodecProbe.java "${files[@]}"
```

The optional Zstandard probe used `io.airlift:aircompressor-v3:3.17` with SHA-256 `805b85518fe6d778663b01fc9cab2cb2a5e0906616c80cba434114a78b6eba48`. It selected the Java classes explicitly. Zstandard sizes are direct compressor output. JDK sizes include the production experiment's raw fallback policy. The CPU measurements are illustrative for this laptop and sample; the probes exercise different codec APIs and buffer handling.

| Fixture | Raw bytes | JDK zlib level 3 bytes | zlib CPU encode / decode | Java Zstandard bytes | Zstandard CPU encode / decode |
| --- | ---: | ---: | ---: | ---: | ---: |
| Region | 594,264 | 42,034 | 4.987 / 1.980 ms | 34,997 | 11.146 / 2.885 ms |
| Gzip NBT | 467 | 467, raw fallback | 0.093 / 0.004 ms | 481 | 0.291 / 0.020 ms |
| YAML | 4,444 | 1,937 | 0.206 / 0.080 ms | 1,916 | 0.842 / 0.830 ms |
| Fixture JAR | 7,613,162 | 6,482,063 | 360.777 / 58.870 ms | 6,476,612 | 78.194 / 13.382 ms |

The region saved about 93% with zlib level 3. The sample JAR saved about 15% at a much higher CPU cost per byte saved. The gzip data saved no bytes. These samples support configurable policy and per-chunk selection. They do not establish a default for populated worlds or production plugins. JDK 25 emitted a terminal deprecation warning for the Java Zstandard implementation's `Unsafe.putInt`. Codec qualification, authenticated negotiation and scheduling under gameplay load remain open. [Airlift implementation notes](https://github.com/airlift/aircompressor#compression-for-java)
