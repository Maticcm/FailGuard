package com.maticcm.failguard.storage.transfer;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.bouncycastle.crypto.digests.Blake3Digest;

/** Experimental fixed-block reconstruction for bounded extents. */
public final class FixedBlockDelta {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final int MIN_BLOCK_BYTES = 256;
    private static final int MAX_BLOCK_BYTES = 64 * 1024;
    private static final int MAX_OPERATIONS = MAX_BYTES / MIN_BLOCK_BYTES;
    private static final int HEADER_ESTIMATE = 80;
    private static final HexFormat HEX = HexFormat.of();
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    public sealed interface Operation permits Copy, Literal {
        int length();
    }

    public record Copy(int offset, int length) implements Operation {
        public Copy {
            if (offset < 0 || length < 1 || length > MAX_BLOCK_BYTES) {
                throw new IllegalArgumentException("Invalid delta copy range");
            }
        }
    }

    public record Literal(byte[] bytes) implements Operation {
        public Literal {
            if (bytes.length < 1 || bytes.length > MAX_BLOCK_BYTES) {
                throw new IllegalArgumentException("Invalid delta literal");
            }
            bytes = bytes.clone();
        }

        @Override public byte[] bytes() {
            return bytes.clone();
        }

        @Override public int length() {
            return bytes.length;
        }
    }

    public record Delta(String baseDigest, String targetDigest, int targetBytes, List<Operation> operations) {
        public Delta {
            if (!DIGEST.matcher(baseDigest).matches() || !DIGEST.matcher(targetDigest).matches()
                    || targetBytes < 0 || targetBytes > MAX_BYTES || operations.size() > MAX_OPERATIONS) {
                throw new IllegalArgumentException("Invalid fixed-block delta");
            }
            operations = List.copyOf(operations);
        }

        public long estimatedBytes() {
            long bytes = HEADER_ESTIMATE;
            for (Operation operation : operations) {
                bytes += 1 + Integer.BYTES;
                bytes += operation instanceof Copy ? Integer.BYTES : operation.length();
            }
            return bytes;
        }
    }

    private record Block(String digest, int length) {
    }

    private FixedBlockDelta() {
    }

    /** Returns empty when a full extent has comparable or lower estimated transmission cost. */
    public static Optional<Delta> plan(byte[] base, byte[] target, int blockBytes, int minimumSavings) throws IOException {
        if (base.length > MAX_BYTES || target.length > MAX_BYTES
                || blockBytes < MIN_BLOCK_BYTES || blockBytes > MAX_BLOCK_BYTES || minimumSavings < 1) {
            throw new IllegalArgumentException("Invalid fixed-block delta limits");
        }
        checkInterrupted();
        if (target.length <= HEADER_ESTIMATE + (long) minimumSavings) {
            return Optional.empty();
        }
        var offsets = new HashMap<Block, Integer>();
        for (int offset = 0; offset < base.length; offset += blockBytes) {
            int length = Math.min(blockBytes, base.length - offset);
            offsets.putIfAbsent(new Block(hash(base, offset, length), length), offset);
        }

        var operations = new ArrayList<Operation>();
        int budget = target.length - minimumSavings - HEADER_ESTIMATE;
        for (int offset = 0; offset < target.length; offset += blockBytes) {
            checkInterrupted();
            int length = Math.min(blockBytes, target.length - offset);
            Integer copy = offsets.get(new Block(hash(target, offset, length), length));
            boolean equal = copy != null && Arrays.equals(base, copy, copy + length, target, offset, offset + length);
            budget -= 1 + Integer.BYTES + (equal ? Integer.BYTES : length);
            if (budget < 0) {
                return Optional.empty();
            }
            operations.add(equal ? new Copy(copy, length)
                    : new Literal(Arrays.copyOfRange(target, offset, offset + length)));
        }
        return Optional.of(new Delta(hash(base, 0, base.length), hash(target, 0, target.length),
                target.length, operations));
    }

    /** Reconstruct only from the exact base and return bytes only after verifying the exact target. */
    public static byte[] apply(byte[] base, Delta delta, int maxTargetBytes) throws IOException {
        if (base.length > MAX_BYTES || maxTargetBytes < 0 || delta.targetBytes() > maxTargetBytes) {
            throw new IOException("Fixed-block delta exceeds verified extent limits");
        }
        if (!hash(base, 0, base.length).equals(delta.baseDigest())) {
            throw new IOException("Fixed-block delta base digest mismatch");
        }
        byte[] target = new byte[delta.targetBytes()];
        int offset = 0;
        for (Operation operation : delta.operations()) {
            checkInterrupted();
            int length = operation.length();
            if (length > target.length - offset) {
                throw new IOException("Fixed-block delta exceeds the expected target length");
            }
            switch (operation) {
                case Copy copy -> {
                    if (copy.offset() > base.length - length) {
                        throw new IOException("Fixed-block delta reads outside its verified base");
                    }
                    System.arraycopy(base, copy.offset(), target, offset, length);
                }
                case Literal literal -> System.arraycopy(literal.bytes, 0, target, offset, length);
            }
            offset += length;
        }
        if (offset != target.length || !hash(target, 0, target.length).equals(delta.targetDigest())) {
            throw new IOException("Fixed-block delta target integrity check failed");
        }
        return target;
    }

    private static String hash(byte[] bytes, int offset, int length) throws InterruptedIOException {
        var digest = new Blake3Digest();
        int end = offset + length;
        for (int position = offset; position < end; ) {
            checkInterrupted();
            int count = Math.min(64 * 1024, end - position);
            digest.update(bytes, position, count);
            position += count;
        }
        byte[] result = new byte[32];
        digest.doFinal(result, 0);
        return HEX.formatHex(result);
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Delta operation interrupted");
        }
    }
}
