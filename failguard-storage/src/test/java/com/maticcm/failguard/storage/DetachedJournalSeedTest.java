package com.maticcm.failguard.storage;

import static org.junit.jupiter.api.Assertions.*;

import com.maticcm.failguard.storage.content.ContentCatalog;
import com.maticcm.failguard.storage.content.RecoveryMembers;
import com.maticcm.failguard.storage.content.RecoveryMembers.Descriptor;
import com.maticcm.failguard.storage.reconcile.DirtyReconciliation;
import com.maticcm.failguard.storage.space.RecoveryHeadroom;
import com.maticcm.failguard.storage.sync.ArtifactPath;
import com.maticcm.failguard.storage.sync.DeploymentPipeline;
import com.maticcm.failguard.storage.sync.DetachedReplica;
import com.maticcm.failguard.storage.sync.InventoryPolicy;
import com.maticcm.failguard.storage.sync.LocalManifestStore;
import com.maticcm.failguard.storage.sync.ReplicaReadiness;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DetachedJournalSeedTest {
    private static final UUID STREAM = new UUID(0, 1);
    private static final UUID OWNER = new UUID(0, 2);
    private static final UUID REPLICA = new UUID(0, 3);
    private static final TickMutation FIRST = new TickMutation(STREAM, new UUID(1, 1), 1, 3, 0, new byte[]{1, 2});
    private static final TickMutation LAST = new TickMutation(STREAM, new UUID(1, 2), 2, 8, 3, new byte[]{3, 4});
    private static final TickMutation NEXT = new TickMutation(STREAM, new UUID(1, 3), 3, 11, 8, new byte[]{5, 6});
    private static final List<Descriptor> MEMBERS = List.of(descriptor(FIRST), descriptor(LAST));
    private static final ArtifactPath PAPER = new ArtifactPath("paper.jar");
    private static final long JOURNAL_LIMIT = 1024 * 1024;

    @TempDir Path temp;
    private Path root;
    private Path catalogRoot;
    private Path seedRoot;
    private DeploymentPipeline pipeline;
    private DetachedReplica.DeploymentInput deployment;
    private RecoveryMembers.Selection selection;
    private RecoveryHeadroom budget;

    @BeforeEach
    void fixture() throws IOException {
        root = temp.toRealPath();
        Path source = Files.createDirectory(root.resolve("source"));
        byte[] jar = {4, 3, 2, 1};
        Files.write(source.resolve(PAPER.value()), jar);
        Path manifests = Files.createDirectory(root.resolve("manifests"));
        Path stage = Files.createDirectory(root.resolve("stage"));
        Path transfer = Files.createDirectory(root.resolve("transfer"));
        Path state = Files.createDirectory(root.resolve("state"));
        catalogRoot = Files.createDirectory(root.resolve("catalog"));
        seedRoot = Files.createDirectory(root.resolve("seed"));
        budget = new RecoveryHeadroom(root, new RecoveryHeadroom.Limits(0, 0, 1, 1));
        pipeline = new DeploymentPipeline(new InventoryPolicy(Set.of(), Set.of(PAPER), Set.of()),
                new LocalManifestStore(manifests), stage, transfer, 16, 8, 1024, 4096);
        String manifest;
        try (var queue = DirtyReconciliation.open(state)) {
            manifest = pipeline.reconcile(queue, source, OWNER, new UUID(0, 4), 1, null,
                    Map.of(PAPER, digest(jar)), Set.of()).orElseThrow().id();
        }
        deployment = new DetachedReplica.DeploymentInput(null, List.of(manifest), source, jar.length);
        var head = new CommittedHead(STREAM, LAST.operation(), LAST.epoch(), LAST.tick(), DurabilityReceipt.digestOf(LAST));
        selection = new RecoveryMembers.Selection(new ContentCatalog.RecoveryGeneration(head, manifest),
                RecoveryMembers.PAPER_SINGLE_CHEST_V1, new UUID(0, 5), "minecraft:overworld", "paper-26.3-273", MEMBERS);
    }

    @Test
    void materializesTheExactHistoryWithoutAdoptingTheActiveEpochOrReplacingAnExistingJournal() throws Exception {
        Path original = Files.writeString(root.resolve("original.fgj"), "existing");
        try (var catalog = catalog(); var readiness = readiness(catalog)) {
            var attempt = attempt(1, readiness);
            try (var held = ready(readiness, attempt);
                 var seed = DetachedJournalSeed.prepare(seedRoot, JOURNAL_LIMIT, budget, held, () -> attempt)) {
                Path candidate = seed.verifyForHandoff(() -> attempt);
                assertEquals(seedRoot.resolve(selection.id() + ".fgj"), candidate);
                assertEquals("existing", Files.readString(original));
                assertEquals(0, budget.snapshot().reservations());
                assertThrows(IOException.class, () -> DetachedJournalSeed.prepare(
                        seedRoot, JOURNAL_LIMIT, budget, held, () -> attempt));
                try (var journal = TickJournal.openSeed(candidate, STREAM, JOURNAL_LIMIT)) {
                    assertEquals(List.of(FIRST, LAST), journal.replayAfter(0));
                    assertTrue(journal.pending().isEmpty());
                    assertThrows(IllegalStateException.class, () -> journal.prepare(NEXT));
                }
                Path receiver = Files.createDirectory(root.resolve("receiver"));
                Files.writeString(receiver.resolve("previous.fgj"), "previous");
                try (var handoff = seed.openReceiverCopy(receiver, budget, () -> attempt)) {
                    var journal = handoff.journal();
                    assertEquals(List.of(FIRST, LAST), journal.replayAfter(0));
                    assertThrows(IOException.class, () -> TickJournal.open(handoff.path(), STREAM, JOURNAL_LIMIT));
                    journal.adoptEpoch(attempt.activeEpoch());
                    assertEquals(TickJournal.State.PREPARED, journal.prepare(NEXT));
                    assertEquals(NEXT, journal.pending().orElseThrow());
                    assertEquals(List.of(FIRST, LAST), journal.replayAfter(0));
                }
                assertEquals("previous", Files.readString(receiver.resolve("previous.fgj")));
                assertEquals(candidate, seed.verifyForHandoff(() -> attempt));
                held.close();
                assertThrows(IOException.class, () -> seed.verifyForHandoff(() -> attempt));
            }
        }
    }

    @Test
    void staleAttemptDuringSeedAssemblyPublishesNothingAndReleasesCapacity() throws Exception {
        try (var catalog = catalog(); var readiness = readiness(catalog)) {
            var attempt = attempt(1, readiness);
            var successor = attempt(2, readiness);
            try (var held = ready(readiness, attempt)) {
                var reads = new AtomicInteger();
                assertThrows(IOException.class, () -> DetachedJournalSeed.prepare(seedRoot, JOURNAL_LIMIT, budget,
                        held, () -> reads.incrementAndGet() < 5 ? attempt : successor));
                assertEquals(5, reads.get());
                assertTrue(Files.notExists(seedRoot.resolve(selection.id() + ".fgj")));
                assertTrue(Files.notExists(seedRoot.resolve(".replica-journal-seed.part")));
                assertEquals(0, budget.snapshot().reservations());
            }
            try (var held = ready(readiness, successor);
                 var seed = DetachedJournalSeed.prepare(seedRoot, JOURNAL_LIMIT, budget, held, () -> successor)) {
                assertTrue(Files.isRegularFile(seed.verifyForHandoff(() -> successor)));
            }
        }
    }

    @Test
    void corruptSeedIsRefusedWithoutTruncationOrReplacement() throws Exception {
        try (var catalog = catalog(); var readiness = readiness(catalog)) {
            var attempt = attempt(1, readiness);
            try (var held = ready(readiness, attempt)) {
                Path candidate;
                try (var seed = DetachedJournalSeed.prepare(seedRoot, JOURNAL_LIMIT, budget, held, () -> attempt)) {
                    candidate = seed.verifyForHandoff(() -> attempt);
                }
                var corrupt = Files.readAllBytes(candidate);
                ByteBuffer.wrap(corrupt).putInt(4, 4096).putInt(8, ~4096);
                Files.write(candidate, corrupt);
                assertThrows(IOException.class, () -> DetachedJournalSeed.prepare(
                        seedRoot, JOURNAL_LIMIT, budget, held, () -> attempt));
                assertArrayEquals(corrupt, Files.readAllBytes(candidate));
            }
        }
    }

    @Test
    void checksTheSeedLimitAndRequiredAdmissionBeforeWriting() throws Exception {
        try (var catalog = catalog(); var readiness = readiness(catalog)) {
            var attempt = attempt(1, readiness);
            try (var held = ready(readiness, attempt)) {
                var noSpace = new RecoveryHeadroom(seedRoot, new RecoveryHeadroom.Limits(Long.MAX_VALUE, 0, 1, 1));
                assertThrows(IOException.class, () -> DetachedJournalSeed.prepare(seedRoot, 64, budget,
                        held, () -> attempt));
                assertThrows(IOException.class, () -> DetachedJournalSeed.prepare(seedRoot, JOURNAL_LIMIT, noSpace,
                        held, () -> attempt));
                try (var entries = Files.list(seedRoot)) {
                    assertEquals(List.of("replica-journal-seed.lock"),
                            entries.map(path -> path.getFileName().toString()).toList());
                }
                Path receiver = Files.createDirectory(root.resolve("receiver"));
                try (var seed = DetachedJournalSeed.prepare(seedRoot, JOURNAL_LIMIT, budget, held, () -> attempt)) {
                    assertThrows(IOException.class, () -> seed.openReceiverCopy(seedRoot, budget, () -> attempt));
                    assertThrows(IOException.class, () -> seed.openReceiverCopy(receiver, noSpace, () -> attempt));
                    try (var entries = Files.list(receiver)) {
                        assertEquals(0, entries.count());
                    }
                }
            }
        }
    }

    @Test
    void abruptFirstPrepareKeepsSeedHeadUntilASeparateDecisionCommitsANewerHead() throws Exception {
        Path candidate;
        Path privateCopy;
        try (var catalog = catalog(); var readiness = readiness(catalog)) {
            var attempt = attempt(1, readiness);
            try (var held = ready(readiness, attempt);
                 var seed = DetachedJournalSeed.prepare(seedRoot, JOURNAL_LIMIT, budget, held, () -> attempt)) {
                candidate = seed.verifyForHandoff(() -> attempt);
                try (var receiver = seed.openReceiverCopy(Files.createDirectory(root.resolve("receiver")),
                        budget, () -> attempt)) {
                    privateCopy = receiver.path();
                }
            }
        }

        String classpath = String.join(java.io.File.pathSeparator, location(PrepareWorker.class),
                location(TickJournal.class), location(org.bouncycastle.crypto.digests.Blake3Digest.class));
        var worker = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, PrepareWorker.class.getName(), privateCopy.toString()).redirectErrorStream(true).start();
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(15), () ->
                    assertEquals("PREPARED", worker.inputReader().readLine()));
        } finally {
            worker.destroyForcibly();
            assertTrue(worker.waitFor(10, TimeUnit.SECONDS));
        }
        var later = new TickMutation(STREAM, new UUID(1, 4), 3, 12, 8, new byte[]{7, 8});
        try (var journal = TickJournal.open(privateCopy, STREAM, JOURNAL_LIMIT)) {
            assertEquals(List.of(FIRST, LAST), journal.replayAfter(0));
            assertEquals(NEXT, journal.pending().orElseThrow());
            assertThrows(IllegalStateException.class, () -> journal.adoptEpoch(4));
            // Standalone oracle supplies the decisions; a connected replica must obtain them from authority.
            journal.recordDecision(3, NEXT.operation(), TickJournal.State.ABORTED);
            journal.prepare(later);
            journal.recordDecision(3, later.operation(), TickJournal.State.COMMITTED);
        }
        try (var journal = TickJournal.open(privateCopy, STREAM, JOURNAL_LIMIT);
             var original = TickJournal.openSeed(candidate, STREAM, JOURNAL_LIMIT)) {
            assertEquals(List.of(FIRST, LAST, later), journal.replayAfter(0));
            assertEquals(List.of(FIRST, LAST), original.replayAfter(0));
        }
    }

    @Test
    void changedAuthorityAfterCopyClosesUnhandedWriterAndPreservesSavedJournals() throws Exception {
        Path receiver = Files.createDirectory(root.resolve("receiver"));
        Path previous = Files.writeString(receiver.resolve("previous.fgj"), "previous");
        try (var catalog = catalog(); var readiness = readiness(catalog)) {
            var attempt = attempt(1, readiness);
            var superseded = attempt(2, readiness);
            try (var held = ready(readiness, attempt);
                 var seed = DetachedJournalSeed.prepare(seedRoot, JOURNAL_LIMIT, budget, held, () -> attempt)) {
                var canonical = Files.readAllBytes(seed.verifyForHandoff(() -> attempt));
                var reads = new AtomicInteger();
                assertThrows(IOException.class, () -> seed.openReceiverCopy(receiver, budget,
                        () -> reads.incrementAndGet() <= 2 ? attempt : superseded));
                assertEquals(3, reads.get());
                assertEquals(0, budget.snapshot().reservations());
                try (var files = Files.list(receiver)) {
                    assertEquals(List.of(previous), files.toList());
                }
                assertEquals("previous", Files.readString(previous));
                assertArrayEquals(canonical, Files.readAllBytes(seedRoot.resolve(selection.id() + ".fgj")));
            }
        }
    }

    public static final class PrepareWorker {
        public static void main(String[] args) throws Exception {
            try (var journal = TickJournal.open(Path.of(args[0]), STREAM, JOURNAL_LIMIT)) {
                journal.adoptEpoch(3);
                if (journal.prepare(NEXT) != TickJournal.State.PREPARED) {
                    throw new IOException("Unexpected prepare state");
                }
                System.out.println("PREPARED");
                new CountDownLatch(1).await();
            }
        }
    }

    private static String location(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private ContentCatalog catalog() throws IOException {
        return ContentCatalog.open(catalogRoot, 16, 1024, 4096);
    }

    private ReplicaReadiness readiness(ContentCatalog catalog) throws IOException {
        return ReplicaReadiness.open(root, REPLICA, new DetachedReplica(pipeline, catalog, budget, budget, budget));
    }

    private ReplicaReadiness.Attempt attempt(long id, ReplicaReadiness readiness) {
        return new ReplicaReadiness.Attempt(new UUID(2, id), OWNER, 3, selection, readiness.instance());
    }

    private ReplicaReadiness.Held ready(ReplicaReadiness readiness, ReplicaReadiness.Attempt attempt) throws IOException {
        return readiness.prepare(attempt, () -> attempt, deployment, MEMBERS, member ->
                new ByteArrayInputStream(MutationCodec.encode(member.key().operation().equals(FIRST.operation()) ? FIRST : LAST)));
    }

    private static Descriptor descriptor(TickMutation mutation) {
        byte[] bytes = MutationCodec.encode(mutation);
        var key = new RecoveryMembers.JournalKey(mutation.epoch(), mutation.tick(), mutation.operation());
        return new Descriptor(key, new ContentCatalog.Blob(digest(bytes), bytes.length));
    }

    private static String digest(byte[] bytes) {
        return HexFormat.of().formatHex(MutationCodec.blake3(bytes));
    }
}
