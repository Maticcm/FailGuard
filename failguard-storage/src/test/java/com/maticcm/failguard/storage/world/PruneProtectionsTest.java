package com.maticcm.failguard.storage.world;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PruneProtectionsTest {
    @TempDir Path temp;
    private static final UUID WORLD = new UUID(0, 3);
    private static final String DIM = "minecraft:overworld";

    @Test
    void persistsScopedAreasAndUsesProtectionToRetainMatchingComparisons() throws IOException {
        var store = new PruneProtections(temp);
        assertThrows(IOException.class, store::read);
        var area = new PruneProtections.Area(new UUID(0, 7), WORLD, DIM, -13, -7, 2, 0);
        store.initialize(List.of(area));
        var verified = new PruneProtections(temp).read();
        assertEquals(1, verified.revision());
        assertEquals(PrunePreview.Safety.BLOCKED, verified.protection(WORLD, DIM, -13, -7));
        assertEquals(PrunePreview.Safety.CLEAR, verified.protection(WORLD, DIM, 3, 0));
        assertEquals(PrunePreview.Safety.CLEAR, verified.protection(WORLD, "minecraft:the_nether", -13, -7));
        assertEquals(PrunePreview.Safety.CLEAR, verified.protection(new UUID(0, 4), DIM, -13, -7));
        var comparison = new PrunePreview.Comparison("a".repeat(64), "a".repeat(64), "b".repeat(64),
                "b".repeat(64), Set.of(PrunePreview.Coverage.values()));
        var result = PrunePreview.evaluate(new PrunePreview.Observations(PrunePreview.Safety.CLEAR,
                verified.protection(WORLD, DIM, 0, 0), PrunePreview.Safety.CLEAR, 1, comparison));
        assertEquals(PrunePreview.Outcome.RETAIN, result.outcome());
        assertEquals(Set.of(PrunePreview.Reason.PROTECTED), result.reasons());
        assertEquals(2, store.replace(1, List.of()).revision());
        assertThrows(IOException.class, () -> store.replace(1, List.of(area)));
        assertEquals(PrunePreview.Safety.CLEAR, store.read().protection(WORLD, DIM, 0, 0));
    }

    @Test
    void refusesToReadOrOverwriteCorruptRules() throws IOException {
        var store = new PruneProtections(temp);
        store.initialize(List.of());
        Path file = temp.resolve("prune-protections.fgp");
        byte[] altered = Files.readAllBytes(file);
        altered[altered.length - 1] ^= 1;
        Files.write(file, altered);
        assertThrows(IOException.class, store::read);
        assertThrows(IOException.class, () -> store.replace(1, List.of()));
        assertArrayEquals(altered, Files.readAllBytes(file));
    }
}
