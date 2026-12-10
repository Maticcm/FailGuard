package com.maticcm.failguard.storage.world;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** Pure speculative prefetch planning with separate memory, disk and transfer budgets. */
public final class ChunkPrefetch {
    private static final int MAX_DESTINATIONS = 256;
    private static final int MAX_WORK = 512;
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    public record Candidate(String digest, long memoryBytes, long diskBytes, long transferBytes) {
        public Candidate {
            if (!DIGEST.matcher(digest).matches() || memoryBytes < 0 || diskBytes < 0 || transferBytes < 0) {
                throw new IllegalArgumentException("Invalid prefetch candidate");
            }
        }
    }

    public record Budget(int jobs, long memoryBytes, long diskBytes, long transferBytes) {
        public Budget {
            if (jobs < 0 || jobs > MAX_WORK || memoryBytes < 0 || diskBytes < 0 || transferBytes < 0) {
                throw new IllegalArgumentException("Invalid prefetch budget");
            }
        }

        private boolean fits(Candidate candidate) {
            return jobs > 0 && candidate.memoryBytes() <= memoryBytes && candidate.diskBytes() <= diskBytes
                    && candidate.transferBytes() <= transferBytes;
        }

        private Budget spend(Candidate candidate) {
            return new Budget(jobs - 1, memoryBytes - candidate.memoryBytes(), diskBytes - candidate.diskBytes(),
                    transferBytes - candidate.transferBytes());
        }
    }

    public record Motion(ChunkPriority.Key earlier, ChunkPriority.Key previous, ChunkPriority.Key current, int horizonChunks) {
        public Motion {
            Objects.requireNonNull(earlier);
            Objects.requireNonNull(previous);
            Objects.requireNonNull(current);
            if (horizonChunks < 0 || horizonChunks > 32) {
                throw new IllegalArgumentException("Invalid prefetch forecast horizon");
            }
        }
    }

    public enum Reason { KNOWN_DESTINATION, MOVEMENT }

    public record Work(ChunkPriority.Key key, Candidate candidate, Reason reason) {
        public Work {
            Objects.requireNonNull(key);
            Objects.requireNonNull(candidate);
            Objects.requireNonNull(reason);
        }
    }

    /** Apply cancellations before starting replacements so both generations cannot spend the same budget. */
    public record Plan(List<Work> cancel, List<Work> keep, List<Work> start, int residentMatches, Budget remaining) {
        public Plan {
            cancel = List.copyOf(cancel);
            keep = List.copyOf(keep);
            start = List.copyOf(start);
        }
    }

    private ChunkPrefetch() {
    }

    public static Plan plan(Motion movement, List<ChunkPriority.Key> knownDestinations,
                            Map<ChunkPriority.Key, Candidate> available, Map<ChunkPriority.Key, String> resident,
                            List<Work> inFlight, Budget budget, boolean requiredWorkWaiting) {
        if (knownDestinations.size() > MAX_DESTINATIONS || inFlight.size() > MAX_WORK) {
            throw new IllegalArgumentException("Too many prefetch hints or in-flight jobs");
        }
        var pending = new HashMap<ChunkPriority.Key, Work>();
        for (Work work : inFlight) {
            if (pending.put(work.key(), work) != null) {
                throw new IllegalArgumentException("Duplicate in-flight prefetch key");
            }
        }
        if (requiredWorkWaiting) {
            return new Plan(inFlight, List.of(), List.of(), 0, budget);
        }

        var destinations = new LinkedHashSet<>(knownDestinations);
        var predicted = new LinkedHashSet<>(destinations);
        projectMovement(movement, predicted);
        var keep = new ArrayList<Work>();
        var fresh = new ArrayList<Work>();
        int hits = 0;
        Budget remaining = budget;
        for (ChunkPriority.Key key : predicted) {
            Candidate candidate = available.get(key);
            if (candidate == null) {
                continue;
            }
            if (candidate.digest().equals(resident.get(key))) {
                hits++;
                continue;
            }
            if (!remaining.fits(candidate)) {
                continue;
            }
            remaining = remaining.spend(candidate);
            var active = pending.get(key);
            if (active != null && active.candidate().equals(candidate)) {
                keep.add(active);
                pending.remove(key);
            } else {
                Reason reason = destinations.contains(key) ? Reason.KNOWN_DESTINATION : Reason.MOVEMENT;
                fresh.add(new Work(key, candidate, reason));
            }
        }
        return new Plan(inFlight.stream().filter(work -> pending.containsKey(work.key())).toList(),
                keep, fresh, hits, remaining);
    }

    private static void projectMovement(Motion motion, LinkedHashSet<ChunkPriority.Key> predicted) {
        ChunkPriority.Key earlier = motion.earlier();
        ChunkPriority.Key from = motion.previous();
        ChunkPriority.Key to = motion.current();
        long dx = (long) to.x() - from.x();
        long dz = (long) to.z() - from.z();
        if (!sameDimension(earlier, from) || !sameDimension(from, to)
                || dx != (long) from.x() - earlier.x() || dz != (long) from.z() - earlier.z()
                || Math.abs(dx) > 1 || Math.abs(dz) > 1 || (dx == 0 && dz == 0)) {
            return;
        }
        for (int step = 1; step <= motion.horizonChunks(); step++) {
            long x = to.x() + dx * step;
            long z = to.z() + dz * step;
            if (x < Integer.MIN_VALUE || x > Integer.MAX_VALUE || z < Integer.MIN_VALUE || z > Integer.MAX_VALUE) {
                return;
            }
            predicted.add(new ChunkPriority.Key(to.world(), to.dimension(), (int) x, (int) z));
        }
    }

    private static boolean sameDimension(ChunkPriority.Key a, ChunkPriority.Key b) {
        return a.world().equals(b.world()) && a.dimension().equals(b.dimension());
    }
}
