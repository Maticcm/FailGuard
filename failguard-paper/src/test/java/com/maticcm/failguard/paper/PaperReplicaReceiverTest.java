package com.maticcm.failguard.paper;

import static org.junit.jupiter.api.Assertions.*;

import com.maticcm.failguard.database.CommitStore;
import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.storage.TickJournal;
import com.maticcm.failguard.storage.TickMutation;
import java.io.IOException;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PaperReplicaReceiverTest {
    private static final UUID STREAM = new UUID(0, 1);
    private static final Fence ACTIVE = new Fence(STREAM, new UUID(0, 2), 3);
    private static final TickMutation FIRST = new TickMutation(STREAM, new UUID(1, 1), 3, 5, 0, new byte[]{1});
    private static final TickMutation NEXT = new TickMutation(STREAM, new UUID(1, 2), 3, 8, 5, new byte[]{2});

    @TempDir Path temp;

    @Test
    void signsAnExactPendingRetryAndThenReplicatesOnlyAfterThePrecedingCommit() throws Exception {
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Path path = temp.toRealPath().resolve("receiver.fgj");
        var decisions = new AtomicReference<>(CommitStore.Outcome.ABSENT);
        var lookups = new AtomicInteger();
        try (var journal = TickJournal.open(path, STREAM, TickJournal.DEFAULT_LIMIT)) {
            journal.adoptEpoch(ACTIVE.epoch());
            var receiver = new PaperReplicaReceiver.JournalBridge(ACTIVE, journal, keys.getPrivate(), mutation -> {
                assertEquals(FIRST, mutation);
                lookups.incrementAndGet();
                return decisions.get();
            });
            assertTrue(receiver.prepare(FIRST).verifies(FIRST, keys.getPublic()));
            assertTrue(receiver.prepare(FIRST).verifies(FIRST, keys.getPublic()));
            assertEquals(0, lookups.get());
            var changed = new TickMutation(STREAM, FIRST.operation(), 3, 5, 0, new byte[]{3});
            assertThrows(IOException.class, () -> receiver.prepare(changed));
            assertThrows(IOException.class, () -> receiver.prepare(NEXT));
            decisions.set(CommitStore.Outcome.CONFLICT);
            assertThrows(IOException.class, () -> receiver.prepare(NEXT));
            assertEquals(FIRST, journal.pending().orElseThrow());
            assertTrue(journal.replayAfter(0).isEmpty());

            decisions.set(CommitStore.Outcome.COMMITTED);
            assertTrue(receiver.prepare(NEXT).verifies(NEXT, keys.getPublic()));
            assertEquals(3, lookups.get());
            assertThrows(IOException.class, () -> receiver.prepare(FIRST));
        }
        try (var reopened = TickJournal.open(path, STREAM, TickJournal.DEFAULT_LIMIT)) {
            assertEquals(List.of(FIRST), reopened.replayAfter(0));
            assertEquals(NEXT, reopened.pending().orElseThrow());
        }
    }

    @Test
    void wrongFenceAndSqlOutageLeaveTheOutstandingPrepareIntact() throws Exception {
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        try (var journal = TickJournal.open(temp.toRealPath().resolve("receiver.fgj"), STREAM, TickJournal.DEFAULT_LIMIT)) {
            journal.adoptEpoch(ACTIVE.epoch());
            var lookups = new AtomicInteger();
            var receiver = new PaperReplicaReceiver.JournalBridge(ACTIVE, journal, keys.getPrivate(), mutation -> {
                lookups.incrementAndGet();
                throw new SQLException("offline database");
            });
            assertTrue(receiver.prepare(FIRST).verifies(FIRST, keys.getPublic()));
            var stale = new TickMutation(STREAM, NEXT.operation(), 2, NEXT.tick(), NEXT.parent(), NEXT.payload());
            var unrelated = new TickMutation(new UUID(2, 1), NEXT.operation(), 3, NEXT.tick(), NEXT.parent(), NEXT.payload());
            assertThrows(IOException.class, () -> receiver.prepare(stale));
            assertThrows(IOException.class, () -> receiver.prepare(unrelated));
            assertEquals(0, lookups.get());
            assertThrows(SQLException.class, () -> receiver.prepare(NEXT));
            assertEquals(1, lookups.get());
            assertEquals(FIRST, journal.pending().orElseThrow());
            assertTrue(journal.replayAfter(0).isEmpty());
        }
    }
}
