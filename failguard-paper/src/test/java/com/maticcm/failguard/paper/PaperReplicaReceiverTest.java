package com.maticcm.failguard.paper;

import static org.junit.jupiter.api.Assertions.*;

import com.maticcm.failguard.database.CommitStore;
import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.storage.CommittedHead;
import com.maticcm.failguard.storage.MutationCodec;
import com.maticcm.failguard.storage.TickJournal;
import com.maticcm.failguard.storage.TickMutation;
import com.maticcm.failguard.storage.content.ContentCatalog;
import com.maticcm.failguard.storage.content.RecoveryMembers;
import com.maticcm.failguard.storage.space.RecoveryHeadroom;
import com.maticcm.failguard.storage.sync.ArtifactPath;
import com.maticcm.failguard.storage.sync.DeploymentManifest;
import com.maticcm.failguard.storage.sync.DeploymentPipeline;
import com.maticcm.failguard.storage.sync.DetachedReplica;
import com.maticcm.failguard.storage.sync.InventoryPolicy;
import com.maticcm.failguard.storage.sync.LocalManifestStore;
import com.maticcm.failguard.storage.sync.ReplicaReadiness;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

    @Test
    void reconstructedReceiverUsesTheVerifiedJournalForTheFirstNewPrepare() throws Exception {
        Path root = temp.toRealPath();
        Path deployment = Files.createDirectory(root.resolve("preinstalled"));
        var jarPath = new ArtifactPath("paper.jar");
        byte[] jar = {1, 2, 3};
        Files.write(deployment.resolve(jarPath.value()), jar);
        var policy = new InventoryPolicy(Set.of(), Set.of(jarPath), Set.of());
        var artifact = DeploymentManifest.Artifact.verify(policy, deployment, jarPath, digest(jar), 1024);
        var manifests = new LocalManifestStore(Files.createDirectory(root.resolve("manifests")));
        var manifest = DeploymentManifest.create(ACTIVE.session(), new UUID(3, 1), 1, Map.of(jarPath, artifact), null);
        manifests.save(manifest);
        var pipeline = new DeploymentPipeline(policy, manifests, Files.createDirectory(root.resolve("stage")),
                Files.createDirectory(root.resolve("transfer")), 8, 8, 4096, 4096);
        var budget = new RecoveryHeadroom(root, new RecoveryHeadroom.Limits(0, 0, 1, 1));
        var previous = new TickMutation(STREAM, new UUID(1, 1), 2, 5, 0, new byte[]{1, 2});
        byte[] canonical = MutationCodec.encode(previous);
        var head = new CommittedHead(STREAM, previous.operation(), previous.epoch(), previous.tick(),
                MutationCodec.blake3(canonical));
        var member = new RecoveryMembers.Descriptor(
                new RecoveryMembers.JournalKey(previous.epoch(), previous.tick(), previous.operation()),
                new ContentCatalog.Blob(digest(canonical), canonical.length));
        var selection = new RecoveryMembers.Selection(new ContentCatalog.RecoveryGeneration(head, manifest.id()),
                RecoveryMembers.PAPER_SINGLE_CHEST_V1, new UUID(3, 2), "minecraft:overworld", "paper-26.3-273",
                List.of(member));
        var local = new DetachedReplica.DeploymentInput(null, List.of(manifest.id()), deployment, jar.length);
        var storage = new PaperReplicaRebuild.JournalStorage(Files.createDirectory(root.resolve("seeds")), budget,
                Files.createDirectory(root.resolve("receiver")), budget);
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        try (var catalog = ContentCatalog.open(Files.createDirectory(root.resolve("catalog")), 8, 1024, 4096);
             var readiness = ReplicaReadiness.open(root, new UUID(3, 3),
                     new DetachedReplica(pipeline, catalog, budget, budget, budget))) {
            var attempt = new ReplicaReadiness.Attempt(new UUID(3, 4), ACTIVE.session(), ACTIVE.epoch(), selection,
                    readiness.instance());
            try (var rebuild = PaperReplicaRebuild.prepare(readiness, attempt, () -> attempt, local, List.of(member),
                    descriptor -> new ByteArrayInputStream(canonical), storage);
                 var receiver = rebuild.takeReceiver(() -> attempt)) {
                var journal = receiver.journal();
                assertEquals(List.of(previous), journal.replayAfter(0));
                assertEquals(attempt, rebuild.evidence(() -> attempt).attempt());
                assertThrows(IOException.class, () -> rebuild.takeReceiver(() -> attempt));
                // Acts for the lead's fenced activation after successful independent SQL verification.
                journal.adoptEpoch(ACTIVE.epoch());
                var bridge = new PaperReplicaReceiver.JournalBridge(ACTIVE, journal, keys.getPrivate(),
                        ignored -> fail("The first new prepare has no pending predecessor"));
                assertTrue(bridge.prepare(NEXT).verifies(NEXT, keys.getPublic()));
                assertEquals(NEXT, journal.pending().orElseThrow());
            }
        }
    }

    private static String digest(byte[] bytes) {
        return HexFormat.of().formatHex(MutationCodec.blake3(bytes));
    }
}
