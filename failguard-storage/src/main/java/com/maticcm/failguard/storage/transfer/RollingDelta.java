package com.maticcm.failguard.storage.transfer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** Experimental rolling matching of target windows against aligned base blocks. */
public final class RollingDelta {
    private static final int MOD_MASK = 0xffff;

    private RollingDelta() {
    }

    /** The resulting operations use the exact-base and exact-target checks in FixedBlockDelta. */
    public static Optional<FixedBlockDelta.Delta> plan(byte[] base, byte[] target, int block, int minimumSavings)
            throws IOException {
        if (base.length > FixedBlockDelta.MAX_BYTES || target.length > FixedBlockDelta.MAX_BYTES
                || block < FixedBlockDelta.MIN_BLOCK_BYTES || block > FixedBlockDelta.MAX_BLOCK_BYTES
                || minimumSavings < 1) {
            throw new IllegalArgumentException("Invalid rolling delta limits");
        }
        if (base.length < block || target.length < block) {
            return Optional.empty();
        }
        var index = new HashMap<Integer, Map<String, Integer>>();
        for (int offset = 0; offset <= base.length - block; offset += block) {
            var weak = Window.at(base, offset, block);
            index.computeIfAbsent(weak.key(), ignored -> new HashMap<>())
                    .putIfAbsent(FixedBlockDelta.hash(base, offset, block), offset);
        }
        int remainingProbes = 1024 + base.length / block * 16;
        var operations = new ArrayList<FixedBlockDelta.Operation>();
        var window = Window.at(target, 0, block);
        int literalStart = 0;
        int offset = 0;
        while (offset <= target.length - block) {
            if ((offset & 0x3ff) == 0) {
                FixedBlockDelta.checkInterrupted();
            }
            var candidates = index.get(window.key());
            Integer copy = null;
            if (candidates != null) {
                if (--remainingProbes < 0) {
                    return Optional.empty();
                }
                copy = candidates.get(FixedBlockDelta.hash(target, offset, block));
            }
            if (copy != null && Arrays.equals(base, copy, copy + block, target, offset, offset + block)) {
                if (!appendLiterals(target, literalStart, offset, operations)
                        || operations.size() == FixedBlockDelta.MAX_OPERATIONS) {
                    return Optional.empty();
                }
                operations.add(new FixedBlockDelta.Copy(copy, block));
                offset += block;
                literalStart = offset;
                if (offset <= target.length - block) {
                    window = Window.at(target, offset, block);
                }
            } else {
                if (offset < target.length - block) {
                    window.advance(target[offset], target[offset + block], block);
                }
                offset++;
            }
        }
        if (!appendLiterals(target, literalStart, target.length, operations)) {
            return Optional.empty();
        }
        var delta = new FixedBlockDelta.Delta(FixedBlockDelta.hash(base, 0, base.length),
                FixedBlockDelta.hash(target, 0, target.length), target.length, operations);
        return delta.estimatedBytes() + minimumSavings <= target.length ? Optional.of(delta) : Optional.empty();
    }

    private static boolean appendLiterals(byte[] target, int from, int to, ArrayList<FixedBlockDelta.Operation> out) {
        while (from < to) {
            if (out.size() == FixedBlockDelta.MAX_OPERATIONS) {
                return false;
            }
            int end = Math.min(to, from + FixedBlockDelta.MAX_BLOCK_BYTES);
            out.add(new FixedBlockDelta.Literal(Arrays.copyOfRange(target, from, end)));
            from = end;
        }
        return true;
    }

    private static final class Window {
        private int sum;
        private int weighted;

        static Window at(byte[] data, int offset, int width) {
            var result = new Window();
            for (int i = 0; i < width; i++) {
                int value = Byte.toUnsignedInt(data[offset + i]);
                result.sum += value;
                result.weighted += (width - i) * value;
            }
            result.sum &= MOD_MASK;
            result.weighted &= MOD_MASK;
            return result;
        }

        void advance(byte removed, byte added, int width) {
            int old = Byte.toUnsignedInt(removed);
            sum = (sum - old + Byte.toUnsignedInt(added)) & MOD_MASK;
            weighted = (weighted - width * old + sum) & MOD_MASK;
        }

        int key() {
            return (weighted << 16) | sum;
        }
    }
}
