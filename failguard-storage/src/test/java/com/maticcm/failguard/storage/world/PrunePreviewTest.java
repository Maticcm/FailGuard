package com.maticcm.failguard.storage.world;

import static com.maticcm.failguard.storage.world.PrunePreview.Outcome.*;
import static com.maticcm.failguard.storage.world.PrunePreview.Reason.*;
import static com.maticcm.failguard.storage.world.PrunePreview.Safety.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.EnumSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PrunePreviewTest {
    private static final String CONTEXT = "a".repeat(64);
    private static final String STATE = "b".repeat(64);
    private static final Set<PrunePreview.Coverage> ALL = Set.of(PrunePreview.Coverage.values());

    @Test
    void missingAndUnknownObservationsRetainEvenAnApparentlyEmptyChunk() {
        var decision = PrunePreview.evaluate(new PrunePreview.Observations(UNKNOWN, UNKNOWN, UNKNOWN, 700, null));
        assertEquals(RETAIN, decision.outcome());
        assertEquals(Set.of(LOAD_STATUS_UNKNOWN, PROTECTION_UNKNOWN, RETENTION_UNKNOWN, MISSING_COMPARISON,
                INCOMPLETE_COVERAGE), decision.reasons());
        assertEquals(ALL, decision.missingCoverage());
        assertEquals(0, decision.potentialPayloadBytes());
    }

    @Test
    void eachMissingSemanticFieldIndependentlyRequiresRetention() {
        for (var field : ALL) {
            var partial = EnumSet.allOf(PrunePreview.Coverage.class);
            partial.remove(field);
            var comparison = new PrunePreview.Comparison(CONTEXT, CONTEXT, STATE, STATE, partial);
            var decision = inspect(comparison);
            assertEquals(RETAIN, decision.outcome(), field.name());
            assertEquals(Set.of(field), decision.missingCoverage());
            assertEquals(Set.of(INCOMPLETE_COVERAGE), decision.reasons());
        }
    }

    @Test
    void contextOrStateMismatchBlocksEvenCompleteCoverage() {
        var comparison = new PrunePreview.Comparison(CONTEXT, STATE, STATE, CONTEXT, ALL);
        var decision = inspect(comparison);
        assertEquals(RETAIN, decision.outcome());
        assertEquals(Set.of(CONTEXT_MISMATCH, CONTENT_MISMATCH), decision.reasons());
    }

    @Test
    void matchingEvidenceRemainsOnlyAReviewAndCannotOverrideAnySafetyBarrier() {
        var comparison = new PrunePreview.Comparison(CONTEXT, CONTEXT, STATE, STATE, ALL);
        var blocked = PrunePreview.evaluate(new PrunePreview.Observations(BLOCKED, BLOCKED, BLOCKED, 700, comparison));
        assertEquals(RETAIN, blocked.outcome());
        assertEquals(Set.of(LOADED, PROTECTED, RETAINED), blocked.reasons());
        assertEquals(0, blocked.potentialPayloadBytes());

        var review = inspect(comparison);
        assertEquals(EQUIVALENCE_REVIEW, review.outcome());
        assertTrue(review.reasons().isEmpty());
        assertEquals(700, review.potentialPayloadBytes());
        assertThrows(UnsupportedOperationException.class, () -> review.reasons().add(LOADED));
        assertThrows(IllegalArgumentException.class,
                () -> new PrunePreview.Comparison("not-a-digest", CONTEXT, STATE, STATE, ALL));
    }

    private static PrunePreview.Decision inspect(PrunePreview.Comparison comparison) {
        return PrunePreview.evaluate(new PrunePreview.Observations(CLEAR, CLEAR, CLEAR, 700, comparison));
    }
}
