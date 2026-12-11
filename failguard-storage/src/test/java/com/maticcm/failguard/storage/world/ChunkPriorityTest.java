package com.maticcm.failguard.storage.world;

import static com.maticcm.failguard.storage.world.ChunkPriority.Reason.*;
import static com.maticcm.failguard.storage.world.ChunkPriority.Tier.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ChunkPriorityTest {
    private static final ChunkPriority.Config CONFIG = new ChunkPriority.Config(1_000, 2, 60_000);

    @Test
    void distinguishesBriefCrossingsFromDwellAndExplainsPersistentSignals() {
        var crossing = score(false, false, false, false, 999, 300, 10, 4);
        assertEquals(BACKGROUND, crossing.tier());
        assertEquals(0, crossing.weight());
        assertEquals(Set.of(), crossing.reasons());
        var visited = score(false, false, false, false, 5_000, 2, 70_000, 4);
        assertEquals(VISITED, visited.tier());
        assertEquals(7, visited.weight());
        assertEquals(Set.of(MEANINGFUL_DWELL, REPEATED_DWELL), visited.reasons());
        var active = score(false, false, false, false, 1_000, 1, 60_000, 2);
        assertEquals(ACTIVE, active.tier());
        assertEquals(32, active.weight());
        assertEquals(70, score(false, false, false, false, Long.MAX_VALUE, Integer.MAX_VALUE, 0, 0).weight());
        assertEquals(Set.of(MEANINGFUL_DWELL, RECENT_DWELL, PLAYER_NEARBY), active.reasons());
        assertEquals(DESTINATION, score(false, false, false, true, 0, 0, 0, 4).tier());
        assertEquals(PERSISTENT, score(false, true, false, true, 0, 0, 0, 4).tier());
        var protectedChunk = score(true, true, true, true, 0, 0, 0, 4);
        assertEquals(PROTECTED, protectedChunk.tier());
        assertEquals(Set.of(ADMIN_PROTECTION, TERRAIN_MODIFIED, PERSISTENT_ASSET, KNOWN_DESTINATION),
                protectedChunk.reasons());
    }

    @Test
    void requiredOrderIsPreservedAndBlocksOptionalWorkWhenRequiredWorkDoesNotFit() {
        var first = new ChunkScheduling.Required(key(1), 2);
        var oversized = new ChunkScheduling.Required(key(2), 8);
        var later = new ChunkScheduling.Required(key(3), 1);
        var background = job(4, 1, 10_000, PROTECTED);
        var batch = ChunkScheduling.select(List.of(first, oversized, later), List.of(background),
                new ChunkScheduling.Budget(5, 6, 2, 1_000));
        assertEquals(List.of(first), batch.required());
        assertTrue(batch.background().isEmpty());
        assertEquals(2, batch.bytes());
    }

    @Test
    void reservesAnAgedSlotAndNeverSchedulesAnOptionalDuplicateOfRequiredWork() {
        var first = new ChunkScheduling.Required(key(1), 2);
        var duplicate = job(1, 1, 15_000, PROTECTED);
        var older = job(2, 4, 12_000, BACKGROUND);
        var protectedChunk = job(3, 3, 1_000, PROTECTED);
        var lower = job(4, 1, 1, ACTIVE);
        var budget = new ChunkScheduling.Budget(3, 9, 1, 5_000);
        var batch = ChunkScheduling.select(List.of(first), List.of(lower, duplicate, protectedChunk, older), budget);
        assertEquals(List.of(first), batch.required());
        assertEquals(List.of(older, protectedChunk), batch.background());
        assertEquals(9, batch.bytes());
        assertThrows(IllegalArgumentException.class, () -> ChunkScheduling.select(
                List.of(), List.of(older, older), budget));
    }

    @Test
    void tierAndWeightOutrankWaitWhenNoAgedSlotIsReserved() {
        var older = new ChunkScheduling.Background(key(3), 1, Long.MAX_VALUE,
                score(false, false, false, false, 50_000, 20, 1, 0));
        var heavier = new ChunkScheduling.Background(key(2), 1, 10,
                score(true, false, false, false, 5_000, 3, 70_000, 4));
        var lighter = new ChunkScheduling.Background(key(1), 1, Long.MAX_VALUE,
                score(true, false, false, false, 1_000, 1, 70_000, 4));
        var selected = ChunkScheduling.select(List.of(), List.of(older, lighter, heavier),
                new ChunkScheduling.Budget(1, 1, 0, 1_000));
        assertEquals(List.of(heavier), selected.background());
    }

    @Test
    void schedulingRemainsDeterministicUnderShuffledInputsAndExtremeWaitTimes() {
        var random = new Random(4902);
        var background = new ArrayList<ChunkScheduling.Background>();
        for (int i = 0; i < 100; i++) {
            background.add(job(i, random.nextInt(20), random.nextLong(Long.MAX_VALUE),
                    ChunkPriority.Tier.values()[random.nextInt(ChunkPriority.Tier.values().length)]));
        }
        var budget = new ChunkScheduling.Budget(20, 200, 3, 1_000);
        var expected = ChunkScheduling.select(List.of(), background, budget);
        assertTrue(expected.bytes() <= budget.bytes());
        assertTrue(expected.background().size() <= budget.jobs());
        for (int i = 0; i < 10; i++) {
            Collections.shuffle(background, random);
            assertEquals(expected, ChunkScheduling.select(List.of(), background, budget));
        }
    }

    private static ChunkPriority.Score score(boolean protectedRegion, boolean modified, boolean asset,
                                             boolean destination, long dwell, int count, long age, long distance) {
        return ChunkPriority.score(new ChunkPriority.Signals(protectedRegion, modified, asset, destination,
                false, dwell, count, age, distance), CONFIG);
    }

    private static ChunkPriority.Key key(int x) {
        return new ChunkPriority.Key(new UUID(0, 1), "minecraft:overworld", x, 0);
    }

    private static ChunkScheduling.Background job(int x, long bytes, long wait, ChunkPriority.Tier tier) {
        return new ChunkScheduling.Background(key(x), bytes, wait, new ChunkPriority.Score(tier, 0, Set.of()));
    }
}
