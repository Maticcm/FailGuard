package com.maticcm.failguard.storage.world;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** Selects a bounded batch. Required work arrives in authoritative execution order. */
public final class ChunkScheduling {
    private static final int MAX_CANDIDATES = 16_384;
    private static final Comparator<Background> PRIORITY = Comparator
            .<Background, ChunkPriority.Tier>comparing(work -> work.score().tier()).reversed()
            .thenComparing(Comparator.comparingInt((Background work) -> work.score().weight()).reversed())
            .thenComparing(Comparator.comparingLong(Background::waitMillis).reversed())
            .thenComparing(Background::key);
    private static final Comparator<Background> OLDEST = Comparator.comparingLong(Background::waitMillis)
            .reversed().thenComparing(Background::key);

    public record Required(ChunkPriority.Key key, long bytes) {
        public Required {
            Objects.requireNonNull(key);
            if (bytes < 0) {
                throw new IllegalArgumentException("Invalid required chunk size");
            }
        }
    }

    public record Background(ChunkPriority.Key key, long bytes, long waitMillis, ChunkPriority.Score score) {
        public Background {
            Objects.requireNonNull(key);
            Objects.requireNonNull(score);
            if (bytes < 0 || waitMillis < 0) {
                throw new IllegalArgumentException("Invalid background chunk work");
            }
        }
    }

    public record Budget(int jobs, long bytes, int agedSlots, long ageMillis) {
        public Budget {
            if (jobs < 0 || jobs > MAX_CANDIDATES || bytes < 0 || agedSlots < 0 || agedSlots > jobs
                    || ageMillis < 1) {
                throw new IllegalArgumentException("Invalid chunk batch budget");
            }
        }
    }

    public record Batch(List<Required> required, List<Background> background, long bytes) {
        public Batch {
            required = List.copyOf(required);
            background = List.copyOf(background);
        }
    }

    private ChunkScheduling() {
    }

    public static Batch select(List<Required> required, List<Background> background, Budget budget) {
        if ((long) required.size() + background.size() > MAX_CANDIDATES) {
            throw new IllegalArgumentException("Too many chunk scheduling candidates");
        }
        var backgroundKeys = new HashSet<ChunkPriority.Key>();
        for (Background work : background) {
            if (!backgroundKeys.add(work.key())) {
                throw new IllegalArgumentException("Background candidates must have unique chunk identities");
            }
        }
        long bytesLeft = budget.bytes();
        int jobs = budget.jobs();
        var mandatory = new ArrayList<Required>();
        var seen = new HashSet<ChunkPriority.Key>();
        for (Required work : required) {
            if (jobs == 0 || work.bytes() > bytesLeft) {
                return new Batch(mandatory, List.of(), budget.bytes() - bytesLeft);
            }
            mandatory.add(work);
            seen.add(work.key());
            bytesLeft -= work.bytes();
            jobs--;
        }

        var optional = new ArrayList<Background>();
        var ranked = new ArrayList<>(background);
        ranked.sort(OLDEST);
        int aged = Math.min(budget.agedSlots(), jobs);
        for (Background work : ranked) {
            if (aged == 0 || work.waitMillis() < budget.ageMillis()) {
                break;
            }
            if (work.bytes() <= bytesLeft && seen.add(work.key())) {
                optional.add(work);
                bytesLeft -= work.bytes();
                aged--;
                jobs--;
            }
        }
        ranked.sort(PRIORITY);
        for (Background work : ranked) {
            if (jobs == 0) {
                break;
            }
            if (work.bytes() <= bytesLeft && seen.add(work.key())) {
                optional.add(work);
                bytesLeft -= work.bytes();
                jobs--;
            }
        }
        return new Batch(mandatory, optional, budget.bytes() - bytesLeft);
    }
}
