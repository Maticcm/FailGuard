package com.maticcm.failguard.storage.transfer;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class FixedBlockDeltaTest {
    @Test
    void reconstructsChangedReorderedAndDuplicatedBlocksAndAShortTail() throws IOException {
        byte[] base = new byte[1024 * 32 + 17];
        new Random(4902).nextBytes(base);
        byte[] target = base.clone();
        System.arraycopy(base, 0, target, 1024, 1024);
        System.arraycopy(base, 1024, target, 0, 1024);
        System.arraycopy(base, 0, target, 2048, 1024);
        target[4096] ^= 1;
        var delta = FixedBlockDelta.plan(base, target, 1024, 100).orElseThrow();
        assertTrue(delta.estimatedBytes() < target.length);
        assertEquals(1, delta.operations().stream().filter(FixedBlockDelta.Literal.class::isInstance).count());
        assertArrayEquals(target, FixedBlockDelta.apply(base, delta, target.length));
    }

    @Test
    void refusesWrongBaseInvalidCopyRangesAndWrongTargetDigest() throws IOException {
        byte[] base = new byte[4096];
        byte[] target = base.clone();
        target[0] = 3;
        var delta = FixedBlockDelta.plan(base, target, 256, 1).orElseThrow();
        byte[] wrongBase = base.clone();
        wrongBase[12] = 9;
        assertThrows(IOException.class, () -> FixedBlockDelta.apply(wrongBase, delta, target.length));
        assertThrows(IOException.class, () -> FixedBlockDelta.apply(base, delta, target.length - 1));
        var corrupt = new FixedBlockDelta.Delta(delta.baseDigest(), delta.targetDigest(), target.length,
                List.of(new FixedBlockDelta.Copy(base.length, 256)));
        assertThrows(IOException.class, () -> FixedBlockDelta.apply(base, corrupt, target.length));
        var wrongHash = new FixedBlockDelta.Delta(delta.baseDigest(), delta.baseDigest(), target.length, delta.operations());
        assertThrows(IOException.class, () -> FixedBlockDelta.apply(base, wrongHash, target.length));
    }

    @Test
    void choosesFullContentForIncomparableAndByteShiftedRandomData() throws IOException {
        var random = new Random(4902);
        byte[] base = new byte[16 * 1024];
        byte[] different = new byte[base.length];
        random.nextBytes(base);
        random.nextBytes(different);
        assertTrue(FixedBlockDelta.plan(base, different, 1024, 1).isEmpty());

        byte[] shifted = Arrays.copyOf(base, base.length + 1);
        System.arraycopy(base, 0, shifted, 1, base.length);
        assertTrue(FixedBlockDelta.plan(base, shifted, 1024, 1).isEmpty());
    }
}
