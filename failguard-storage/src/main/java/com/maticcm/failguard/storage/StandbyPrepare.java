package com.maticcm.failguard.storage;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.util.Objects;

/** Runs on the replication I/O thread. The standby alone holds the receipt signing key. */
public final class StandbyPrepare {
    private final TickJournal journal;
    private final PrivateKey key;

    public StandbyPrepare(TickJournal journal, PrivateKey key) {
        this.journal = Objects.requireNonNull(journal);
        this.key = Objects.requireNonNull(key);
    }

    public DurabilityReceipt prepare(TickMutation mutation) throws IOException, GeneralSecurityException {
        if (journal.prepare(mutation) == TickJournal.State.ABORTED) {
            throw new IllegalStateException("Prepared mutation was already aborted");
        }
        return DurabilityReceipt.sign(mutation, key);
    }
}
