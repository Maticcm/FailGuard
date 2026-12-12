package com.maticcm.failguard.testing;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SerialTransferOracleTest {
    private static final String BOOT = "0123456789ABCDEF0123456789ABCDEF";

    @Test
    void acceptsTwoOriginalEpochDecisionsAndExactReplacementReadiness() {
        assertDoesNotThrow(() -> SerialTransferOracle.verify(List.of(
                decision(1, 0, 1, 1, 0, false),
                decision(2, 1, 1, 1, 1, true)), BOOT));
    }

    @Test
    void refusesASecondCommitThatDoesNotExtendTheFirst() {
        assertThrows(IllegalStateException.class, () -> SerialTransferOracle.verify(List.of(
                decision(1, 0, 1, 1, 0, false),
                decision(2, 0, 1, 1, 1, true)), BOOT));
    }

    @Test
    void refusesAThirdDecisionEvenWithTheExpectedReadiness() {
        assertThrows(IllegalStateException.class, () -> SerialTransferOracle.verify(List.of(
                decision(1, 0, 1, 1, 0, false),
                decision(2, 1, 1, 1, 1, true),
                decision(3, 2, 1, 0, 0, false)), BOOT));
    }

    @Test
    void refusesADecisionFromReplacementEpoch() {
        assertThrows(IllegalStateException.class, () -> SerialTransferOracle.verify(List.of(
                decision(1, 0, 1, 1, 0, false),
                decision(2, 1, 2, 1, 1, true)), BOOT));
    }

    @Test
    void refusesDuplicatePermitsAndMismatchedReadiness() {
        var first = decision(1, 0, 1, 1, 0, false);
        assertThrows(IllegalStateException.class, () -> SerialTransferOracle.verify(List.of(
                first, decision(2, 1, 1, 2, 1, true)), BOOT));
        assertThrows(IllegalStateException.class, () -> SerialTransferOracle.verify(List.of(
                first, decision(2, 1, 1, 1, 1, false)), BOOT));
        assertThrows(IllegalStateException.class, () -> SerialTransferOracle.verify(List.of(
                first, decision(2, 1, 1, 1, 1, true)), "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF"));
    }

    private static SerialTransferOracle.Decision decision(long sequence, long parent, long originEpoch,
                                                          int permits, int readiness, boolean exactReadiness) {
        return new SerialTransferOracle.Decision(sequence, parent, originEpoch, "operation-" + sequence,
                "digest-" + sequence, 2, "replacement", BOOT, 1, "original", BOOT,
                permits, true, readiness, exactReadiness);
    }
}
