package com.maticcm.failguard.testing;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SerialTransferOracleTest {
    private static final UUID BOOT = new UUID(0, 1);
    private static final UUID PRIMARY = new UUID(0, 2);
    private static final UUID REPLACEMENT = new UUID(0, 3);
    private static final UUID FIRST = new UUID(0, 4);
    private static final UUID SECOND = new UUID(0, 5);
    private static final String FIRST_DIGEST = "AE".repeat(32);
    private static final String SECOND_DIGEST = "BC".repeat(32);
    private static final SerialTransferOracle.Expected EXPECTED = new SerialTransferOracle.Expected(BOOT, PRIMARY,
            REPLACEMENT, new SerialTransferOracle.Prepared(FIRST, FIRST_DIGEST),
            new SerialTransferOracle.Prepared(SECOND, SECOND_DIGEST));

    @Test
    void acceptsTwoOriginalEpochDecisionsAndExactReplacementReadiness() {
        assertDoesNotThrow(() -> SerialTransferOracle.verify(List.of(
                decision(1, 0, 1, 1, 0, false),
                decision(2, 1, 1, 1, 1, true)), EXPECTED));
    }

    @Test
    void refusesASecondCommitThatDoesNotExtendTheFirst() {
        assertThrows(IllegalStateException.class, () -> SerialTransferOracle.verify(List.of(
                decision(1, 0, 1, 1, 0, false),
                decision(2, 0, 1, 1, 1, true)), EXPECTED));
    }

    @Test
    void refusesAThirdDecisionEvenWithTheExpectedReadiness() {
        assertThrows(IllegalStateException.class, () -> SerialTransferOracle.verify(List.of(
                decision(1, 0, 1, 1, 0, false),
                decision(2, 1, 1, 1, 1, true),
                decision(3, 2, 1, 0, 0, false)), EXPECTED));
    }

    @Test
    void refusesADecisionFromReplacementEpoch() {
        assertThrows(IllegalStateException.class, () -> SerialTransferOracle.verify(List.of(
                decision(1, 0, 1, 1, 0, false),
                decision(2, 1, 2, 1, 1, true)), EXPECTED));
    }

    @Test
    void refusesDuplicatePermitsAndMismatchedReadiness() {
        var first = decision(1, 0, 1, 1, 0, false);
        assertThrows(IllegalStateException.class, () -> SerialTransferOracle.verify(List.of(
                first, decision(2, 1, 1, 2, 1, true)), EXPECTED));
        assertThrows(IllegalStateException.class, () -> SerialTransferOracle.verify(List.of(
                first, decision(2, 1, 1, 1, 1, false)), EXPECTED));
        assertThrows(IllegalStateException.class, () -> SerialTransferOracle.verify(List.of(
                first, decision(2, 1, 1, 1, 1, true)),
                new SerialTransferOracle.Expected(new UUID(0, 9), PRIMARY, REPLACEMENT,
                        EXPECTED.first(), EXPECTED.second())));
    }

    @Test
    void refusesSelfConsistentForeignOperationAndDigest() {
        var first = decision(1, 0, 1, 1, 0, false);
        assertThrows(IllegalStateException.class, () -> SerialTransferOracle.verify(List.of(
                first, secondDecision(new UUID(0, 6), SECOND_DIGEST, PRIMARY, REPLACEMENT)), EXPECTED));
        assertThrows(IllegalStateException.class, () -> SerialTransferOracle.verify(List.of(
                first, secondDecision(SECOND, "FF".repeat(32), PRIMARY, REPLACEMENT)), EXPECTED));
    }

    @Test
    void refusesInternallyMatchedReadinessAndClosureForForeignOwners() {
        for (var owners : List.of(List.of(new UUID(0, 6), REPLACEMENT), List.of(PRIMARY, new UUID(0, 7)))) {
            var first = new SerialTransferOracle.Decision(1, 0, 1, hex(FIRST), FIRST_DIGEST,
                    2, hex(owners.getLast()), hex(BOOT), 1, hex(owners.getFirst()), hex(BOOT),
                    1, true, 0, false);
            var second = secondDecision(SECOND, SECOND_DIGEST, owners.getFirst(), owners.getLast());
            assertThrows(IllegalStateException.class, () -> SerialTransferOracle.verify(List.of(first, second), EXPECTED));
        }
    }

    private static SerialTransferOracle.Decision decision(long sequence, long parent, long originEpoch,
                                                          int permits, int readiness, boolean exactReadiness) {
        return new SerialTransferOracle.Decision(sequence, parent, originEpoch, hex(sequence == 1 ? FIRST : SECOND),
                sequence == 1 ? FIRST_DIGEST : SECOND_DIGEST, 2, hex(REPLACEMENT), hex(BOOT), 1, hex(PRIMARY), hex(BOOT),
                permits, true, readiness, exactReadiness);
    }

    private static SerialTransferOracle.Decision secondDecision(UUID operation, String digest, UUID primary,
                                                                UUID replacement) {
        return new SerialTransferOracle.Decision(2, 1, 1, hex(operation), digest,
                2, hex(replacement), hex(BOOT), 1, hex(primary), hex(BOOT), 1, true, 1, true);
    }

    private static String hex(UUID id) {
        return id.toString().replace("-", "");
    }
}
