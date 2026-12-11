package com.maticcm.failguard.storage.world;

import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Scores background work from observed signals. Authoritative work uses a separate queue. */
public final class ChunkPriority {
    private static final Pattern DIMENSION = Pattern.compile("[a-z0-9._-]{1,64}:[a-z0-9/._-]{1,128}");

    public record Key(UUID world, String dimension, int x, int z) implements Comparable<Key> {
        public Key {
            Objects.requireNonNull(world);
            if (!DIMENSION.matcher(dimension).matches()) {
                throw new IllegalArgumentException("Invalid dimension key");
            }
        }

        @Override
        public int compareTo(Key other) {
            int order = world.compareTo(other.world);
            if (order == 0) {
                order = dimension.compareTo(other.dimension);
            }
            if (order == 0) {
                order = Integer.compare(x, other.x);
            }
            return order == 0 ? Integer.compare(z, other.z) : order;
        }
    }

    public enum Tier { BACKGROUND, VISITED, ACTIVE, DESTINATION, PERSISTENT, PROTECTED }

    public enum Reason {
        ADMIN_PROTECTION, TERRAIN_MODIFIED, PERSISTENT_ASSET, KNOWN_DESTINATION, IMPORTANT_NEIGHBOR,
        PLAYER_NEARBY, RECENT_DWELL, REPEATED_DWELL, MEANINGFUL_DWELL
    }

    public record Config(long minDwellMillis, int nearbyChunks, long recentMillis) {
        public Config {
            if (minDwellMillis < 1 || nearbyChunks < 0 || recentMillis < 1) {
                throw new IllegalArgumentException("Invalid chunk priority configuration");
            }
        }
    }

    public record Signals(boolean protectedRegion, boolean modified, boolean persistentAsset,
                          boolean knownDestination, boolean importantNeighbor, long longestVisitMillis,
                          int visitsMeetingDwell, long millisSinceQualifiedVisit, long nearestPlayerChunks) {
        public Signals {
            if (longestVisitMillis < 0 || visitsMeetingDwell < 0 || millisSinceQualifiedVisit < 0
                    || nearestPlayerChunks < 0) {
                throw new IllegalArgumentException("Invalid chunk priority observation");
            }
        }
    }

    public record Score(Tier tier, int weight, Set<Reason> reasons) {
        public Score {
            Objects.requireNonNull(tier);
            reasons = Set.copyOf(reasons);
        }
    }

    private ChunkPriority() {
    }

    public static Score score(Signals observed, Config config) {
        var reasons = EnumSet.noneOf(Reason.class);
        if (observed.protectedRegion()) {
            reasons.add(Reason.ADMIN_PROTECTION);
        }
        if (observed.modified()) {
            reasons.add(Reason.TERRAIN_MODIFIED);
        }
        if (observed.persistentAsset()) {
            reasons.add(Reason.PERSISTENT_ASSET);
        }
        if (observed.knownDestination()) {
            reasons.add(Reason.KNOWN_DESTINATION);
        }
        if (observed.importantNeighbor()) {
            reasons.add(Reason.IMPORTANT_NEIGHBOR);
        }
        boolean near = observed.nearestPlayerChunks() <= config.nearbyChunks();
        if (near) {
            reasons.add(Reason.PLAYER_NEARBY);
        }
        boolean dwell = observed.longestVisitMillis() >= config.minDwellMillis();
        boolean recent = dwell && observed.millisSinceQualifiedVisit() <= config.recentMillis();
        if (dwell) {
            reasons.add(Reason.MEANINGFUL_DWELL);
        }
        if (recent) {
            reasons.add(Reason.RECENT_DWELL);
        }
        if (dwell && observed.visitsMeetingDwell() >= 2) {
            reasons.add(Reason.REPEATED_DWELL);
        }
        Tier tier;
        if (observed.protectedRegion()) {
            tier = Tier.PROTECTED;
        } else if (observed.modified() || observed.persistentAsset()) {
            tier = Tier.PERSISTENT;
        } else if (observed.knownDestination()) {
            tier = Tier.DESTINATION;
        } else if (near || recent || observed.importantNeighbor()) {
            tier = Tier.ACTIVE;
        } else {
            tier = dwell ? Tier.VISITED : Tier.BACKGROUND;
        }

        int weight = dwell ? (int) Math.min(20, observed.longestVisitMillis() / config.minDwellMillis())
                + Math.min(20, observed.visitsMeetingDwell()) : 0;
        if (near) {
            weight += 20;
        }
        if (recent) {
            weight += 10;
        }
        return new Score(tier, weight, reasons);
    }
}
