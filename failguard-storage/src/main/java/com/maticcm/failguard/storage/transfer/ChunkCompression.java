package com.maticcm.failguard.storage.transfer;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Arrays;
import java.util.Set;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/** Local codec selection and bounded frame decoding. Transport must authenticate and bound the enclosing frame. */
public final class ChunkCompression {
    public enum Codec { RAW, ZLIB }

    public enum ContentHint { COMPRESSIBLE_OR_UNKNOWN, ALREADY_COMPRESSED }

    public record Limits(int maxChunkBytes, int maxExpansionRatio, int minimumSavingsBytes, int level) {
        public Limits {
            if (maxChunkBytes < 1 || maxChunkBytes > 4 * 1024 * 1024 || maxExpansionRatio < 1
                    || minimumSavingsBytes < 1 || level < 0 || level > 9) {
                throw new IllegalArgumentException("Invalid chunk compression limits");
            }
        }
    }

    public record Encoded(Codec codec, int originalBytes, byte[] payload) {
        public Encoded {
            payload = payload.clone();
        }

        @Override
        public byte[] payload() {
            return payload.clone();
        }
    }

    private ChunkCompression() {
    }

    /** RAW is the baseline. Enable ZLIB only for peers with the capability and applicable limits. */
    public static Encoded encode(byte[] bytes, ContentHint hint, Set<Codec> peerCodecs, Limits limits)
            throws IOException {
        if (bytes.length > limits.maxChunkBytes()) {
            throw new IOException("Uncompressed chunk exceeds the codec limit");
        }
        checkInterrupted();
        int maxCompressed = bytes.length - limits.minimumSavingsBytes();
        if (hint == ContentHint.ALREADY_COMPRESSED || !peerCodecs.contains(Codec.ZLIB)
                || limits.level() == 0 || maxCompressed < 1) {
            return new Encoded(Codec.RAW, bytes.length, bytes);
        }
        var deflater = new Deflater(limits.level());
        try {
            deflater.setInput(bytes);
            deflater.finish();
            byte[] candidate = new byte[maxCompressed];
            int size = 0;
            while (!deflater.finished() && size < candidate.length) {
                checkInterrupted();
                int written = deflater.deflate(candidate, size, Math.min(64 * 1024, candidate.length - size));
                if (written == 0 && !deflater.finished()) {
                    throw new IOException("Chunk compression could not make progress");
                }
                size += written;
            }
            if (deflater.finished() && withinRatio(bytes.length, size, limits.maxExpansionRatio())) {
                return new Encoded(Codec.ZLIB, bytes.length, Arrays.copyOf(candidate, size));
            }
            return new Encoded(Codec.RAW, bytes.length, bytes);
        } finally {
            deflater.end();
        }
    }

    public static byte[] decode(Codec codec, int originalBytes, byte[] encoded,
                                Set<Codec> negotiated, Limits limits) throws IOException {
        if (originalBytes < 0 || originalBytes > limits.maxChunkBytes()
                || encoded.length > limits.maxChunkBytes()) {
            throw new IOException("Chunk exceeds the negotiated codec size limit");
        }
        checkInterrupted();
        if (codec == Codec.RAW) {
            if (originalBytes != encoded.length) {
                throw new IOException("Uncompressed chunk length mismatch");
            }
            return encoded.clone();
        }
        if (codec != Codec.ZLIB || !negotiated.contains(Codec.ZLIB)
                || !withinRatio(originalBytes, encoded.length, limits.maxExpansionRatio())) {
            throw new IOException("Chunk codec or expansion ratio is outside the negotiated limits");
        }
        var inflater = new Inflater();
        try {
            inflater.setInput(encoded);
            byte[] output = new byte[originalBytes];
            byte[] overflow = new byte[1];
            int offset = 0;
            while (!inflater.finished()) {
                checkInterrupted();
                int read;
                if (offset == output.length) {
                    read = inflater.inflate(overflow);
                    if (read != 0) {
                        throw new IOException("Inflated chunk exceeds its expected length");
                    }
                } else {
                    read = inflater.inflate(output, offset, Math.min(64 * 1024, output.length - offset));
                }
                if (read == 0 && !inflater.finished()) {
                    throw new IOException("Truncated or unsupported compressed chunk");
                }
                offset += read;
            }
            if (offset != originalBytes || inflater.getRemaining() != 0) {
                throw new IOException("Compressed chunk length or trailing data mismatch");
            }
            return output;
        } catch (DataFormatException malformed) {
            throw new IOException("Invalid compressed chunk");
        } finally {
            inflater.end();
        }
    }

    private static boolean withinRatio(int original, int encoded, int ratio) {
        return encoded > 0 && original <= (long) encoded * ratio;
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Chunk codec interrupted");
        }
    }
}
