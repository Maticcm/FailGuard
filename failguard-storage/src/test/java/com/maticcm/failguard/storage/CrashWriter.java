package com.maticcm.failguard.storage;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

public final class CrashWriter {
    public static void main(String[] args) throws Exception {
        var journal = TickJournal.open(Path.of(args[0]), TickJournalTest.STREAM, TickJournal.DEFAULT_LIMIT);
        var mutation = TickJournalTest.transfer(1, 1, 0, 7, 3);
        journal.adoptEpoch(1);
        if (!args[1].equals("before-prepare")) {
            journal.prepare(mutation);
        }
        if (args[1].equals("after-commit")) {
            journal.recordDecision(1, mutation.operation(), TickJournal.State.COMMITTED);
        }
        System.out.println("BARRIER");
        new CountDownLatch(1).await();
    }
}
