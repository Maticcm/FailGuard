package com.maticcm.failguard.storage.world;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Manual next-visit simulation with an empty one-step cache on each sample. */
public final class ChunkPrefetchBenchmark {
    private static final UUID WORLD = new UUID(0, 5);
    private static final ChunkPrefetch.Candidate PAYLOAD = new ChunkPrefetch.Candidate("1".repeat(64), 512,
            4096, 4096);

    private ChunkPrefetchBenchmark() {
    }

    public static void main(String[] args) {
        var line = new ArrayList<ChunkPriority.Key>();
        var zigzag = new ArrayList<ChunkPriority.Key>();
        var path = new ArrayList<ChunkPriority.Key>();
        for (int step = 0; step < 100; step++) {
            line.add(key(step, 0));
            zigzag.add(key(step, step % 2));
            path.add(key(step, step / 20));
        }
        run("straight", line);
        run("zigzag", zigzag);
        run("mostly-straight", path);
    }

    private static void run(String name, List<ChunkPriority.Key> trace) {
        int predictions = 0;
        int useful = 0;
        int samples = trace.size() - 3;
        for (int i = 2; i < trace.size() - 1; i++) {
            var current = trace.get(i);
            var available = new HashMap<ChunkPriority.Key, ChunkPrefetch.Candidate>();
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    available.put(key(current.x() + dx, current.z() + dz), PAYLOAD);
                }
            }
            var plan = ChunkPrefetch.plan(new ChunkPrefetch.Motion(trace.get(i - 2), trace.get(i - 1), current, 1),
                    List.of(), available, Map.of(), List.of(),
                    new ChunkPrefetch.Budget(1, PAYLOAD.memoryBytes(), PAYLOAD.diskBytes(), PAYLOAD.transferBytes()), false);
            predictions += plan.start().size();
            var visited = trace.get(i + 1);
            if (plan.start().stream().anyMatch(work -> work.key().equals(visited))) {
                useful++;
            }
        }
        System.out.printf("%s visits=%d predictions=%d hits=%d useful_bytes=%d wasted_bytes=%d max_extra_disk=%d%n",
                name, samples, predictions, useful, useful * PAYLOAD.transferBytes(),
                (predictions - useful) * PAYLOAD.transferBytes(), PAYLOAD.diskBytes());
    }

    private static ChunkPriority.Key key(int x, int z) {
        return new ChunkPriority.Key(WORLD, "minecraft:overworld", x, z);
    }
}
