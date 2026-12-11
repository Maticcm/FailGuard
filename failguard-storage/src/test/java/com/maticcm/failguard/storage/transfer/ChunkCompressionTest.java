package com.maticcm.failguard.storage.transfer;

import static com.maticcm.failguard.storage.transfer.ChunkCompression.Codec.*;
import static com.maticcm.failguard.storage.transfer.ChunkCompression.ContentHint.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Arrays;
import java.util.Random;
import java.util.Set;
import java.util.zip.Deflater;
import org.junit.jupiter.api.Test;

class ChunkCompressionTest {
    private static final Set<ChunkCompression.Codec> ZLIB_PEER = Set.of(RAW, ZLIB);
    private static final ChunkCompression.Limits LIMITS = new ChunkCompression.Limits(256 * 1024, 512, 16, 3);

    @Test
    void compressesRepetitiveContentWithPortableZlibAndFallsBackForIncompressibleBytes() throws IOException {
        byte[] source = repeatedFixture();
        var compressed = ChunkCompression.encode(source, COMPRESSIBLE_OR_UNKNOWN, ZLIB_PEER, LIMITS);
        assertEquals(ZLIB, compressed.codec());
        assertTrue(compressed.payload().length < source.length);
        assertArrayEquals(source, ChunkCompression.decode(ZLIB, source.length, compressed.payload(), ZLIB_PEER, LIMITS));

        byte[] random = new byte[source.length];
        new Random(2).nextBytes(random);
        var raw = ChunkCompression.encode(random, COMPRESSIBLE_OR_UNKNOWN, ZLIB_PEER, LIMITS);
        assertEquals(RAW, raw.codec());
        assertArrayEquals(random, ChunkCompression.decode(RAW, random.length, raw.payload(), Set.of(RAW), LIMITS));
        assertEquals(RAW, ChunkCompression.encode(source, COMPRESSIBLE_OR_UNKNOWN, Set.of(RAW), LIMITS).codec());
        assertEquals(RAW, ChunkCompression.encode(new byte[0], COMPRESSIBLE_OR_UNKNOWN, ZLIB_PEER, LIMITS).codec());
        assertEquals(RAW, ChunkCompression.encode(source, ALREADY_COMPRESSED, ZLIB_PEER, LIMITS).codec());
        byte[] encoded = raw.payload();
        encoded[0] ^= 1;
        assertArrayEquals(random, raw.payload());
    }

    @Test
    void rejectsTruncationCorruptChecksumsTrailingBytesAndWrongLengths() throws IOException {
        byte[] source = repeatedFixture();
        byte[] frame = ChunkCompression.encode(source, COMPRESSIBLE_OR_UNKNOWN, ZLIB_PEER, LIMITS).payload();
        for (byte[] invalid : new byte[][] {Arrays.copyOf(frame, frame.length - 1),
                Arrays.copyOf(frame, frame.length + 1), frame.clone()}) {
            if (invalid.length == frame.length) {
                invalid[invalid.length - 1] ^= 1;
            }
            assertThrows(IOException.class, () -> ChunkCompression.decode(ZLIB, source.length, invalid, ZLIB_PEER, LIMITS));
        }
        assertThrows(IOException.class, () -> ChunkCompression.decode(ZLIB, source.length - 1, frame, ZLIB_PEER, LIMITS));
        assertThrows(IOException.class, () -> ChunkCompression.decode(ZLIB, source.length + 1, frame, ZLIB_PEER, LIMITS));
        assertThrows(IOException.class, () -> ChunkCompression.decode(ZLIB, source.length, frame, Set.of(RAW), LIMITS));
        assertThrows(IOException.class, () -> ChunkCompression.decode(RAW, 1, new byte[0], Set.of(RAW), LIMITS));
    }

    @Test
    void enforcesRatioAndAbsoluteSizeBeforeAllocatingDecodedBytes() throws IOException {
        byte[] data = new byte[128 * 1024];
        var strict = new ChunkCompression.Limits(256 * 1024, 8, 1, 3);
        assertEquals(RAW, ChunkCompression.encode(data, COMPRESSIBLE_OR_UNKNOWN, ZLIB_PEER, strict).codec());

        var deflater = new Deflater();
        byte[] frame;
        try {
            deflater.setInput(data);
            deflater.finish();
            byte[] encoded = new byte[1024];
            frame = Arrays.copyOf(encoded, deflater.deflate(encoded));
            assertTrue(deflater.finished());
        } finally {
            deflater.end();
        }
        assertThrows(IOException.class, () -> ChunkCompression.decode(ZLIB, data.length, frame, ZLIB_PEER, strict));
        assertThrows(IOException.class, () -> ChunkCompression.decode(ZLIB, Integer.MAX_VALUE, frame, ZLIB_PEER, LIMITS));
        assertThrows(IOException.class, () -> ChunkCompression.encode(new byte[LIMITS.maxChunkBytes() + 1], COMPRESSIBLE_OR_UNKNOWN, ZLIB_PEER, LIMITS));
    }

    @Test
    void stopsOnInterruption() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(InterruptedIOException.class,
                    () -> ChunkCompression.encode(new byte[10], COMPRESSIBLE_OR_UNKNOWN, ZLIB_PEER, LIMITS));
            assertThrows(InterruptedIOException.class,
                    () -> ChunkCompression.decode(RAW, 1, new byte[1], Set.of(RAW), LIMITS));
        } finally {
            Thread.interrupted();
        }
    }

    private static byte[] repeatedFixture() {
        byte[] pattern = new byte[512];
        new Random(1).nextBytes(pattern);
        byte[] fixture = new byte[128 * 1024];
        for (int offset = 0; offset < fixture.length; offset += pattern.length) {
            System.arraycopy(pattern, 0, fixture, offset, pattern.length);
        }
        return fixture;
    }
}
