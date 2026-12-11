package com.maticcm.failguard.storage.world;

import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Read-only evaluation of candidate evidence. The decision carries no authorization to remove data. */
public final class PrunePreview {
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    public enum Coverage {
        BLOCK_STATES, STRUCTURES, RESOURCE_EXTRACTION, CONTAINERS_AND_LOOT, PERSISTENT_ENTITIES,
        BLOCK_ENTITIES, SCHEDULED_TICKS, FLUIDS, REDSTONE, POINTS_OF_INTEREST, NEIGHBOR_DEPENDENCIES,
        PLUGIN_METADATA
    }

    public enum Safety { UNKNOWN, CLEAR, BLOCKED }

    public enum Reason {
        LOADED, LOAD_STATUS_UNKNOWN, PROTECTED, PROTECTION_UNKNOWN, RETAINED, RETENTION_UNKNOWN,
        MISSING_COMPARISON, CONTEXT_MISMATCH, INCOMPLETE_COVERAGE, CONTENT_MISMATCH
    }

    public enum Outcome { RETAIN, EQUIVALENCE_REVIEW }

    /** Each digest binds seed, exact game version, generator, configuration and datapack identities. */
    public record Comparison(String storedContext, String regeneratedContext, String storedState,
                             String regeneratedState, Set<Coverage> coverage) {
        public Comparison {
            validateDigest(storedContext);
            validateDigest(regeneratedContext);
            validateDigest(storedState);
            validateDigest(regeneratedState);
            coverage = Set.copyOf(coverage);
        }
    }

    /** Null comparison means this source has no independent regeneration evidence. */
    public record Observations(Safety load, Safety protection, Safety retention, long storedBytes,
                               Comparison comparison) {
        public Observations {
            Objects.requireNonNull(load);
            Objects.requireNonNull(protection);
            Objects.requireNonNull(retention);
            if (storedBytes < 0) {
                throw new IllegalArgumentException("Invalid stored chunk size");
            }
        }
    }

    /** Payload bytes are a logical estimate. Physical savings depend on region compaction. */
    public record Decision(Outcome outcome, Set<Reason> reasons, Set<Coverage> missingCoverage,
                           long potentialPayloadBytes) {
        public Decision {
            reasons = Set.copyOf(reasons);
            missingCoverage = Set.copyOf(missingCoverage);
        }
    }

    private PrunePreview() {
    }

    public static Decision evaluate(Observations observations) {
        var reasons = EnumSet.noneOf(Reason.class);
        recordSafety(observations.load(), Reason.LOADED, Reason.LOAD_STATUS_UNKNOWN, reasons);
        recordSafety(observations.protection(), Reason.PROTECTED, Reason.PROTECTION_UNKNOWN, reasons);
        recordSafety(observations.retention(), Reason.RETAINED, Reason.RETENTION_UNKNOWN, reasons);

        var missing = EnumSet.allOf(Coverage.class);
        Comparison comparison = observations.comparison();
        if (comparison == null) {
            reasons.add(Reason.MISSING_COMPARISON);
        } else {
            if (!comparison.storedContext().equals(comparison.regeneratedContext())) {
                reasons.add(Reason.CONTEXT_MISMATCH);
            }
            if (!comparison.storedState().equals(comparison.regeneratedState())) {
                reasons.add(Reason.CONTENT_MISMATCH);
            }
            missing.removeAll(comparison.coverage());
        }
        if (!missing.isEmpty()) {
            reasons.add(Reason.INCOMPLETE_COVERAGE);
        }
        boolean review = reasons.isEmpty();
        return new Decision(review ? Outcome.EQUIVALENCE_REVIEW : Outcome.RETAIN, reasons, missing,
                review ? observations.storedBytes() : 0);
    }

    private static void recordSafety(Safety safety, Reason blocked, Reason unknown, Set<Reason> reasons) {
        switch (safety) {
            case UNKNOWN -> reasons.add(unknown);
            case BLOCKED -> reasons.add(blocked);
            case CLEAR -> { }
        }
    }

    private static void validateDigest(String value) {
        if (value == null || !DIGEST.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid comparison digest");
        }
    }
}
