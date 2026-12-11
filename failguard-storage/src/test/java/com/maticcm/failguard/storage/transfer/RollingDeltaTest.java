package com.maticcm.failguard.storage.transfer;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

class RollingDeltaTest {
    @Test
    void reconstructsShiftedTargetsThatForceFullReplacementWithFixedBlocks() throws IOException {
        byte[] base = new byte[128 * 1024];
        new Random(4902).nextBytes(base);
        byte[] shifted = new byte[base.length + 37];
        System.arraycopy(base, 0, shifted, 37, base.length);
        assertTrue(FixedBlockDelta.plan(base, shifted, 4096, 1024).isEmpty());
        var rolling = RollingDelta.plan(base, shifted, 4096, 1024).orElseThrow();
        assertTrue(rolling.estimatedBytes() < 1024);
        assertArrayEquals(shifted, FixedBlockDelta.apply(base, rolling, shifted.length));
        base[5] ^= 1;
        assertThrows(IOException.class, () -> FixedBlockDelta.apply(base, rolling, shifted.length));
    }

    @Test
    void weakChecksumCollisionCannotBecomeAFalseCopy() throws IOException {
        byte[] base = new byte[4096];
        Arrays.fill(base, (byte) 8);
        byte[] target = base.clone();
        target[0] = 9;
        target[1] = 6;
        target[2] = 9;
        var delta = RollingDelta.plan(base, target, 256, 1).orElseThrow();
        assertTrue(delta.operations().getFirst() instanceof FixedBlockDelta.Literal);
        assertArrayEquals(target, FixedBlockDelta.apply(base, delta, target.length));
    }

    @Test
    void fallsBackForUnrelatedContent() throws IOException {
        byte[] base = new byte[16 * 1024];
        byte[] target = new byte[base.length];
        var random = new Random(17);
        random.nextBytes(base);
        random.nextBytes(target);
        assertTrue(RollingDelta.plan(base, target, 1024, 1).isEmpty());
    }
}
