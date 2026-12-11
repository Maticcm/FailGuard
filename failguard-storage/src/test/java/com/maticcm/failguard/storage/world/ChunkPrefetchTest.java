package com.maticcm.failguard.storage.world;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ChunkPrefetchTest {
    private static final ChunkPrefetch.Candidate CONTENT = new ChunkPrefetch.Candidate("1".repeat(64), 1, 2, 3);

    @Test
    void forecastsForwardChunksAndUsesDestinationAndEachBudget() {
        var dest = key(20);
        var motion = new ChunkPrefetch.Motion(key(-1), key(0), key(1), 3);
        var available = Map.of(dest, CONTENT, key(2), CONTENT, key(3), CONTENT, key(4), CONTENT);
        var result = ChunkPrefetch.plan(motion, List.of(dest, dest), available,
                Map.of(key(2), CONTENT.digest()), List.of(), new ChunkPrefetch.Budget(10, 4, 4, 9), false);
        assertEquals(1, result.residentMatches());
        assertEquals(List.of(dest, key(3)), result.start().stream().map(ChunkPrefetch.Work::key).toList());
        assertEquals(List.of(ChunkPrefetch.Reason.KNOWN_DESTINATION, ChunkPrefetch.Reason.MOVEMENT),
                result.start().stream().map(ChunkPrefetch.Work::reason).toList());
        assertEquals(new ChunkPrefetch.Budget(8, 2, 0, 3), result.remaining());
        for (var budget : List.of(new ChunkPrefetch.Budget(10, 0, 9, 9),
                new ChunkPrefetch.Budget(10, 9, 1, 9), new ChunkPrefetch.Budget(10, 9, 9, 2),
                new ChunkPrefetch.Budget(0, 9, 9, 9))) {
            var skipped = ChunkPrefetch.plan(motion, List.of(dest), available, Map.of(), List.of(), budget, false);
            assertTrue(skipped.start().isEmpty());
        }
    }

    @Test
    void cancelsObsoleteOrChangedPredictionsAndPausesForRequiredWork() {
        var movement = new ChunkPrefetch.Motion(key(-1), key(0), key(1), 3);
        var stale = work(20, CONTENT);
        var changed = work(3, new ChunkPrefetch.Candidate("2".repeat(64), 1, 2, 3));
        var stillUseful = work(2, CONTENT);
        var inFlight = List.of(stale, changed, stillUseful);
        var budget = new ChunkPrefetch.Budget(2, 2, 4, 6);
        var available = Map.of(key(2), CONTENT, key(3), CONTENT, key(4), CONTENT);
        var result = ChunkPrefetch.plan(movement, List.of(), available, Map.of(), inFlight, budget, false);
        assertEquals(List.of(stale, changed), result.cancel());
        assertEquals(List.of(stillUseful), result.keep());
        assertEquals(List.of(work(3, CONTENT)), result.start());
        var paused = ChunkPrefetch.plan(movement, List.of(), available, Map.of(), inFlight, budget, true);
        assertEquals(inFlight, paused.cancel());
        assertTrue(paused.start().isEmpty());
        assertTrue(paused.keep().isEmpty());
        assertEquals(budget, paused.remaining());
    }

    @Test
    void avoidsProjectingTeleportsOrWrappingCoordinates() {
        var budget = new ChunkPrefetch.Budget(4, 4, 8, 12);
        var available = Map.of(key(Integer.MIN_VALUE), CONTENT, key(32), CONTENT);
        for (var motion : List.of(new ChunkPrefetch.Motion(key(Integer.MAX_VALUE - 2), key(Integer.MAX_VALUE - 1), key(Integer.MAX_VALUE), 4),
                new ChunkPrefetch.Motion(key(-31), key(0), key(31), 4),
                new ChunkPrefetch.Motion(key(31), key(30), key(31), 4))) {
            var result = ChunkPrefetch.plan(motion, List.of(), available, Map.of(), List.of(), budget, false);
            assertTrue(result.start().isEmpty());
        }
    }

    private static ChunkPriority.Key key(int x) {
        return new ChunkPriority.Key(new UUID(0, 1), "minecraft:overworld", x, 0);
    }

    private static ChunkPrefetch.Work work(int x, ChunkPrefetch.Candidate candidate) {
        return new ChunkPrefetch.Work(key(x), candidate, ChunkPrefetch.Reason.MOVEMENT);
    }
}
