package com.maticcm.failguard.storage.sync;

import static org.junit.jupiter.api.Assertions.*;

import com.maticcm.failguard.storage.CommittedHead;
import com.maticcm.failguard.storage.MutationCodec;
import com.maticcm.failguard.storage.TickMutation;
import com.maticcm.failguard.storage.content.ContentCatalog;
import com.maticcm.failguard.storage.content.ContentCatalog.Blob;
import com.maticcm.failguard.storage.content.ContentCatalog.RecoveryGeneration;
import com.maticcm.failguard.storage.content.RecoveryMembers;
import com.maticcm.failguard.storage.content.RecoveryMembers.Descriptor;
import com.maticcm.failguard.storage.content.RecoveryMembers.JournalKey;
import com.maticcm.failguard.storage.content.RecoveryMembers.Selection;
import com.maticcm.failguard.storage.fs.LocalCustody;
import com.maticcm.failguard.storage.reconcile.DirtyReconciliation;
import com.maticcm.failguard.storage.space.RecoveryHeadroom;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DetachedReplicaTest {
    private static final UUID NODE = new UUID(2, 1);
    private static final UUID DEPLOYMENT = new UUID(2, 2);
    private static final UUID REPLICA = new UUID(2, 3);
    private static final ArtifactPath PAPER = new ArtifactPath("paper.jar");
    private static final ArtifactPath PLUGIN = new ArtifactPath("plugins/fixture.jar");
    private static final byte[] COMMON = {1, 2};
    private static final byte[] OLD = {3, 4};
    private static final byte[] CURRENT = {5, 6};
    private static final TickMutation JOURNAL = new TickMutation(new UUID(3, 1), new UUID(3, 2), 1, 3, 0,
            new byte[]{7, 8});
    private static final byte[] CANONICAL = MutationCodec.encode(JOURNAL);
    private static final Descriptor MEMBER = new Descriptor(new JournalKey(JOURNAL.epoch(), JOURNAL.tick(),
            JOURNAL.operation()), new Blob(digest(CANONICAL), CANONICAL.length));

    @TempDir Path temp;
    private Path source;
    private Path staged;
    private Path content;
    private DeploymentPipeline pipeline;
    private LocalManifestStore manifests;
    private InventoryPolicy policy;
    private String oldId;
    private String currentId;

    @BeforeEach
    void fixture() throws IOException {
        Path root = temp.toRealPath();
        source = Files.createDirectory(root.resolve("source"));
        Files.createDirectory(source.resolve("plugins"));
        manifests = new LocalManifestStore(Files.createDirectory(root.resolve("manifests")));
        Path transfer = Files.createDirectory(root.resolve("transfer"));
        Path state = Files.createDirectory(root.resolve("state"));
        staged = Files.createDirectory(root.resolve("staged"));
        content = Files.createDirectory(root.resolve("content"));
        policy = new InventoryPolicy(Set.of(), Set.of(PAPER, PLUGIN), Set.of());
        pipeline = new DeploymentPipeline(policy, manifests, staged, transfer, 16, 8, 1024, 4096);
        Files.write(source.resolve(PAPER.value()), COMMON);
        Files.write(source.resolve(PLUGIN.value()), OLD);
        try (var queue = DirtyReconciliation.open(state)) {
            oldId = publish(queue, null, OLD, 1);
            pipeline.stage(oldId, null, List.of(oldId), source, COMMON.length + OLD.length);
            Files.write(source.resolve(PLUGIN.value()), CURRENT);
            queue.request(DirtyReconciliation.Reason.PERIODIC);
            currentId = publish(queue, oldId, CURRENT, 2);
        }
    }

    @Test
    void rebuildsExactDeploymentAndJournalAndReopensWithoutSourceOrPublicationClaim() throws Exception {
        try (var catalog = catalog()) {
            var rebuild = rebuild(catalog);
            assertThrows(IOException.class, () -> rebuild.reopen(selection(currentId)));
            // Only the changed artifact fits the budget; the other member must come from the old stage.
            Files.delete(source.resolve(PAPER.value()));
            try (var prepared = rebuild.prepare(selection(currentId), transfer(), List.of(MEMBER),
                    member -> new ByteArrayInputStream(CANONICAL))) {
                assertEquals(currentId, prepared.checkedDeployment().manifestId());
                assertEquals(DeploymentStaging.Durability.FILES_FORCED_AND_ATOMICALLY_PUBLISHED,
                        prepared.deploymentDurability());
                assertEquals(RecoveryMembers.Durability.CATALOG_FILES_FORCED_AND_ATOMICALLY_PUBLISHED,
                        prepared.journalReceipt().durability());
                assertEquals(selection(currentId), prepared.journalReceipt().selection());
                var journal = prepared.openJournalMember(MEMBER.key());
                assertEquals(JOURNAL, MutationCodec.decode(journal.readAllBytes()));
                assertArrayEquals(COMMON, Files.readAllBytes(staged.resolve(currentId).resolve(PAPER.value())));
                assertArrayEquals(OLD, Files.readAllBytes(staged.resolve(oldId).resolve(PLUGIN.value())));
                assertArrayEquals(CURRENT, Files.readAllBytes(staged.resolve(currentId).resolve(PLUGIN.value())));
                prepared.close();
                assertThrows(IOException.class, journal::read);
            }
        }
        Files.delete(source.resolve(PLUGIN.value()));
        try (var catalog = catalog();
             var reopened = rebuild(catalog).reopen(selection(currentId))) {
            assertEquals(DeploymentStaging.Durability.VERIFIED_ONLY, reopened.deploymentDurability());
            assertEquals(RecoveryMembers.Durability.VERIFIED_ONLY, reopened.journalReceipt().durability());
            assertThrows(IOException.class, () -> rebuild(catalog).reopen(selection(oldId)));
        }
    }

    @Test
    void refusesDeploymentCorruptedWhileJournalArrivesAndOnFreshReopen() throws Exception {
        try (var catalog = catalog()) {
            var rebuild = rebuild(catalog);
            Path target = staged.resolve(currentId).resolve(PLUGIN.value());
            var failure = assertThrows(IOException.class, () -> rebuild.prepare(selection(currentId), transfer(),
                    List.of(MEMBER), member -> {
                        Files.write(target, OLD);
                        return new ByteArrayInputStream(CANONICAL);
                    }));
            assertTrue(failure.getMessage().contains("Staged deployment integrity"));
            assertEquals(1, catalog.inspect().references());
        }
        try (var catalog = catalog()) {
            assertThrows(IOException.class, () -> rebuild(catalog).reopen(selection(currentId)));
            assertArrayEquals(OLD, Files.readAllBytes(staged.resolve(oldId).resolve(PLUGIN.value())));
        }
    }

    @Test
    void refusesDeploymentWritesWithoutRequiredFilesystemAdmission() throws Exception {
        try (var catalog = catalog()) {
            var limited = new RecoveryHeadroom(content, new RecoveryHeadroom.Limits(Long.MAX_VALUE, 0, 1, 1));
            var rebuild = new DetachedReplica(pipeline, catalog, limited, limited, limited);
            var failure = assertThrows(IOException.class, () -> rebuild.prepare(selection(currentId), transfer(),
                    List.of(MEMBER), member -> fail("Deployment should fail before opening journal payloads")));
            assertEquals("Insufficient required deployment capacity", failure.getMessage());
            assertTrue(Files.notExists(staged.resolve(currentId)));
            assertEquals(0, catalog.inspect().references());
            assertEquals(0, limited.snapshot().reservations());

            var shared = new RecoveryHeadroom(content, new RecoveryHeadroom.Limits(0, 0, 1, 1));
            var separate = new DetachedReplica(pipeline, catalog, shared, shared, limited);
            assertThrows(IOException.class, () -> separate.prepare(selection(currentId), transfer(), List.of(MEMBER),
                    member -> fail("Same-filesystem roots require the same admission budget")));
            try (var retried = rebuild(catalog).prepare(selection(currentId), transfer(), List.of(MEMBER),
                    member -> new ByteArrayInputStream(CANONICAL))) {
                assertEquals(currentId, retried.checkedDeployment().manifestId());
            }
        }
    }

    @Test
    void qualifiesReplicaAdmissionOnSeparateFilesystems() throws Exception {
        String path = System.getenv("FAILGUARD_TEST_REPLICA_VOLUME");
        Assumptions.assumeTrue(path != null, "Separate disposable replica volume not supplied");
        Path transfer = Path.of(path).toRealPath();
        assertNotEquals(Files.getFileStore(staged), Files.getFileStore(transfer));
        try (var files = Files.list(transfer)) {
            assertEquals(0, files.count(), "Transfer fixture directory must be empty");
        }
        var separatePipeline = new DeploymentPipeline(policy, manifests, staged, transfer, 16, 8, 1024, 4096);
        var stageBudget = new RecoveryHeadroom(staged, new RecoveryHeadroom.Limits(0, 0, 1, 1));
        var limitedTransfer = new RecoveryHeadroom(transfer, new RecoveryHeadroom.Limits(Long.MAX_VALUE, 0, 1, 1));
        try (var catalog = catalog()) {
            var refused = new DetachedReplica(separatePipeline, catalog, stageBudget, stageBudget, limitedTransfer);
            assertThrows(IOException.class, () -> refused.prepare(selection(currentId), transfer(), List.of(MEMBER),
                    member -> fail("Transfer admission should fail before opening journal payloads")));
            assertEquals(0, stageBudget.snapshot().reservations());
            try (var files = Files.list(transfer)) {
                assertEquals(0, files.count());
            }
            assertTrue(Files.notExists(staged.resolve(currentId)));
            var transferBudget = new RecoveryHeadroom(transfer, new RecoveryHeadroom.Limits(0, 0, 1, 1));
            var replica = new DetachedReplica(separatePipeline, catalog, stageBudget, stageBudget, transferBudget);
            try (var ready = replica.prepare(selection(currentId), transfer(), List.of(MEMBER),
                    member -> new ByteArrayInputStream(CANONICAL))) {
                assertArrayEquals(CURRENT, Files.readAllBytes(ready.checkedDeployment().directory().resolve(PLUGIN.value())));
                assertEquals(DeploymentStaging.Durability.FILES_FORCED_AND_ATOMICALLY_PUBLISHED,
                        ready.deploymentDurability());
                assertEquals(0, transferBudget.snapshot().reservations());
            }
        }
    }

    @Test
    void survivesWorkerDeathBetweenDeploymentPublicationAndJournalReceipt() throws Exception {
        var worker = startWorker("preparation");
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(15), () ->
                    assertEquals("DEPLOYMENT_PUBLISHED", worker.inputReader().readLine()));
        } finally {
            worker.destroyForcibly();
            assertTrue(worker.waitFor(10, TimeUnit.SECONDS));
        }

        assertArrayEquals(CURRENT, Files.readAllBytes(pipeline.verify(currentId).directory().resolve(PLUGIN.value())));
        Files.delete(source.resolve(PAPER.value()));
        Files.delete(source.resolve(PLUGIN.value()));
        try (var catalog = catalog()) {
            assertEquals(0, catalog.inspect().references());
            assertThrows(IOException.class, () -> rebuild(catalog).reopen(selection(currentId)));
            var noDownloads = new DetachedReplica.DeploymentInput(oldId, List.of(currentId), source, 0);
            try (var resumed = rebuild(catalog).prepare(selection(currentId), noDownloads, List.of(MEMBER),
                    member -> new ByteArrayInputStream(CANONICAL))) {
                assertEquals(DeploymentStaging.Durability.VERIFIED_ONLY, resumed.deploymentDurability());
                assertEquals(RecoveryMembers.Durability.CATALOG_FILES_FORCED_AND_ATOMICALLY_PUBLISHED,
                        resumed.journalReceipt().durability());
            }
        }
    }

    @Test
    void readinessBindsTheExactCurrentAttemptAndKeepsBothStoragePins() throws Exception {
        try (var catalog = catalog();
             var readiness = ReplicaReadiness.open(temp.toRealPath(), REPLICA, rebuild(catalog))) {
            var selection = selection(currentId);
            var attempt = new ReplicaReadiness.Attempt(new UUID(4, 1), NODE, 2, selection, readiness.instance());
            var current = new AtomicReference<>(attempt);
            for (var stale : List.of(
                    new ReplicaReadiness.Attempt(new UUID(4, 2), NODE, 2, selection, readiness.instance()),
                    new ReplicaReadiness.Attempt(attempt.id(), new UUID(4, 3), 2, selection, readiness.instance()),
                    new ReplicaReadiness.Attempt(attempt.id(), NODE, 3, selection, readiness.instance()),
                    new ReplicaReadiness.Attempt(attempt.id(), NODE, 2, selection(oldId), readiness.instance()),
                    new ReplicaReadiness.Attempt(attempt.id(), NODE, 2, selection,
                            new ReplicaReadiness.Instance(new UUID(4, 4), readiness.instance().custody())),
                    new ReplicaReadiness.Attempt(attempt.id(), NODE, 2, selection,
                            new ReplicaReadiness.Instance(REPLICA, new UUID(4, 5))))) {
                current.set(stale);
                assertThrows(IOException.class, () -> readiness.prepare(attempt, current::get, transfer(),
                        List.of(MEMBER), member -> fail("A stale attempt opened recovery bytes")));
            }
            assertEquals(0, catalog.inspect().references());
            current.set(attempt);
            try (var held = readiness.prepare(attempt, current::get, transfer(), List.of(MEMBER), DetachedReplicaTest::journal)) {
                var evidence = held.evidence(current::get);
                assertEquals(attempt, evidence.attempt());
                assertEquals(selection.id(), evidence.recoverySelectionId());
                assertEquals(selection.memberSetId(), evidence.memberSetId());
                assertEquals(RecoveryMembers.Durability.CATALOG_FILES_FORCED_AND_ATOMICALLY_PUBLISHED,
                        evidence.journalDurability());
                assertThrows(IOException.class, readiness::close);
                assertThrows(IOException.class, catalog::close);
                assertThrows(IOException.class, () -> rebuild(catalog).reopen(selection));
                assertThrows(IOException.class, () -> ReplicaReadiness.open(temp.toRealPath(), REPLICA, rebuild(catalog)));

                var member = held.openJournalMember(current::get, MEMBER.key());
                assertEquals(JOURNAL, MutationCodec.decode(member.readAllBytes()));
                var reads = new AtomicInteger();
                assertThrows(IOException.class, () -> held.openJournalMember(
                        () -> reads.incrementAndGet() == 1 ? attempt : null, MEMBER.key()));
                assertEquals(2, reads.get());
                assertThrows(IOException.class, () -> held.evidence(current::get));
                held.close();
                assertThrows(IOException.class, member::read);
            }
            assertEquals(1, catalog.inspect().references());
        }
    }

    @Test
    void restartedReplicaRequiresFreshCustodyAndRepeatPublicationQualification() throws Exception {
        var selection = selection(currentId);
        ReplicaReadiness.Attempt old;
        try (var catalog = catalog();
             var first = ReplicaReadiness.open(temp.toRealPath(), REPLICA, rebuild(catalog))) {
            old = new ReplicaReadiness.Attempt(new UUID(4, 1), NODE, 2, selection, first.instance());
            try (var held = first.prepare(old, () -> old, transfer(), List.of(MEMBER), DetachedReplicaTest::journal)) {
                assertEquals(old, held.evidence(() -> old).attempt());
            }
            try (var integrity = rebuild(catalog).reopen(selection)) {
                assertEquals(DeploymentStaging.Durability.VERIFIED_ONLY, integrity.deploymentDurability());
            }
        }
        try (var catalog = catalog();
             var restarted = ReplicaReadiness.open(temp.toRealPath(), REPLICA, rebuild(catalog))) {
            assertNotEquals(old.replica().custody(), restarted.instance().custody());
            assertThrows(IOException.class, () -> restarted.prepare(old, () -> old, transfer(), List.of(MEMBER),
                    member -> fail("The old custody instance must not reopen an attempt")));
            var fresh = new ReplicaReadiness.Attempt(new UUID(4, 2), NODE, 2, selection, restarted.instance());
            try (var held = restarted.prepare(fresh, () -> fresh, transfer(), List.of(MEMBER),
                    member -> fail("Verified retained bytes should be reused"))) {
                var evidence = held.evidence(() -> fresh);
                assertEquals(fresh, evidence.attempt());
                assertEquals(DeploymentStaging.Durability.FORCED_FILES_WITH_ATOMIC_PUBLICATION_RECORD,
                        evidence.deploymentDurability());
                assertEquals(RecoveryMembers.Durability.CATALOG_FILES_FORCED_AND_ATOMICALLY_PUBLISHED,
                        evidence.journalDurability());
            }
        }
    }

    @Test
    void readinessRejectsAuthorityChangeDuringReverificationAndLaterMemberCorruption() throws Exception {
        var selection = selection(currentId);
        try (var catalog = catalog();
             var readiness = ReplicaReadiness.open(temp.toRealPath(), REPLICA, rebuild(catalog))) {
            var attempt = new ReplicaReadiness.Attempt(new UUID(4, 1), NODE, 2, selection, readiness.instance());
            var successor = new ReplicaReadiness.Attempt(new UUID(4, 2), NODE, 2, selection, readiness.instance());
            var reads = new AtomicInteger();
            assertThrows(IOException.class, () -> readiness.prepare(attempt,
                    () -> reads.incrementAndGet() < 3 ? attempt : successor,
                    transfer(), List.of(MEMBER), DetachedReplicaTest::journal));
            assertEquals(3, reads.get());
            Path journal = content.resolve("blobs").resolve(MEMBER.blob().digest());
            byte[] corrupt = CANONICAL.clone();
            corrupt[corrupt.length - 1] ^= 1;
            try (var held = readiness.prepare(successor, () -> successor, transfer(), List.of(MEMBER),
                    member -> fail("Verified retained bytes should be reused"))) {
                Files.write(journal, corrupt);
                assertThrows(IOException.class, () -> held.evidence(() -> successor));
            }
            Files.write(journal, CANONICAL);
            var finalAttempt = new ReplicaReadiness.Attempt(new UUID(4, 3), NODE, 2, selection, readiness.instance());
            try (var held = readiness.prepare(finalAttempt, () -> finalAttempt, transfer(),
                    List.of(MEMBER), DetachedReplicaTest::journal)) {
                Files.write(staged.resolve(currentId).resolve(PLUGIN.value()), OLD);
                assertThrows(IOException.class, () -> held.evidence(() -> finalAttempt));
            }
        }
    }

    @Test
    void readinessDoesNotReuseACorruptDeploymentPublicationRecord() throws Exception {
        var selection = selection(currentId);
        Path publication = staged.resolve(".replica-publication-" + currentId);
        try (var catalog = catalog();
             var readiness = ReplicaReadiness.open(temp.toRealPath(), REPLICA, rebuild(catalog))) {
            var attempt = new ReplicaReadiness.Attempt(new UUID(4, 1), NODE, 2, selection, readiness.instance());
            try (var held = readiness.prepare(attempt, () -> attempt, transfer(), List.of(MEMBER),
                    DetachedReplicaTest::journal)) {
                assertEquals(DeploymentStaging.Durability.FORCED_FILES_WITH_ATOMIC_PUBLICATION_RECORD,
                        held.evidence(() -> attempt).deploymentDurability());
                byte[] corrupt = Files.readAllBytes(publication);
                corrupt[0] ^= 1;
                Files.write(publication, corrupt);
                assertThrows(IOException.class, () -> held.evidence(() -> attempt));
            }
        }
        try (var catalog = catalog();
             var restarted = ReplicaReadiness.open(temp.toRealPath(), REPLICA, rebuild(catalog))) {
            var fresh = new ReplicaReadiness.Attempt(new UUID(4, 2), NODE, 2, selection, restarted.instance());
            assertThrows(IOException.class, () -> restarted.prepare(fresh, () -> fresh, transfer(), List.of(MEMBER),
                    member -> fail("Deployment record verification should reuse existing journal bytes")));
            try (var integrity = rebuild(catalog).reopen(selection)) {
                assertEquals(DeploymentStaging.Durability.VERIFIED_ONLY, integrity.deploymentDurability());
            }
        }
    }

    @Test
    void abruptlyTerminatedReadyReplicaCannotReuseItsAttemptOnRestart() throws Exception {
        var worker = startWorker("readiness");
        UUID processCustody;
        try {
            String ready = assertTimeoutPreemptively(Duration.ofSeconds(15), () -> worker.inputReader().readLine());
            assertNotNull(ready);
            assertTrue(ready.startsWith("READY "), ready);
            processCustody = UUID.fromString(ready.substring("READY ".length()));
            for (Path lock : List.of(temp.toRealPath().resolve("replica-readiness.lock"),
                    staged.resolve("replica-deployment.lock"))) {
                assertThrows(LocalCustody.Busy.class, () -> {
                    try (var unexpected = LocalCustody.acquire(lock)) {
                        fail("The ready replica should still hold its process and deployment custody");
                    }
                });
            }
        } finally {
            worker.destroyForcibly();
            assertTrue(worker.waitFor(10, TimeUnit.SECONDS));
        }

        var selection = selection(currentId);
        var old = new ReplicaReadiness.Attempt(new UUID(4, 1), NODE, 2, selection,
                new ReplicaReadiness.Instance(REPLICA, processCustody));
        try (var catalog = catalog();
             var restarted = ReplicaReadiness.open(temp.toRealPath(), REPLICA, rebuild(catalog))) {
            assertNotEquals(old.replica().custody(), restarted.instance().custody());
            assertThrows(IOException.class, () -> restarted.prepare(old, () -> old, transfer(), List.of(MEMBER),
                    member -> fail("An abruptly terminated attempt must not reopen")));
            var fresh = new ReplicaReadiness.Attempt(new UUID(4, 2), NODE, 2, selection, restarted.instance());
            try (var held = restarted.prepare(fresh, () -> fresh, transfer(), List.of(MEMBER),
                    member -> fail("The fresh attempt can reuse the verified journal"))) {
                assertEquals(fresh, held.evidence(() -> fresh).attempt());
            }
        }
    }

    private Process startWorker(String mode) throws Exception {
        String classpath = String.join(java.io.File.pathSeparator, location(Worker.class),
                location(DetachedReplica.class), location(org.bouncycastle.crypto.digests.Blake3Digest.class));
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, Worker.class.getName(), temp.toRealPath().toString(), oldId, currentId, mode)
                .redirectErrorStream(true).start();
    }

    public static final class Worker {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]);
            var policy = new InventoryPolicy(Set.of(), Set.of(PAPER, PLUGIN), Set.of());
            var manifests = new LocalManifestStore(root.resolve("manifests"));
            var pipeline = new DeploymentPipeline(policy, manifests, root.resolve("staged"), root.resolve("transfer"),
                    16, 8, 1024, 4096);
            Path content = root.resolve("content");
            try (var catalog = ContentCatalog.open(content, 16, 1024, 4096)) {
                var budget = new RecoveryHeadroom(content, new RecoveryHeadroom.Limits(0, 0, 1, 1));
                var rebuild = new DetachedReplica(pipeline, catalog, budget, budget, budget);
                var input = new DetachedReplica.DeploymentInput(args[1], List.of(args[2]),
                        root.resolve("source"), CURRENT.length);
                if (args[3].equals("readiness")) {
                    try (var readiness = ReplicaReadiness.open(root, REPLICA, rebuild)) {
                        var attempt = new ReplicaReadiness.Attempt(new UUID(4, 1), NODE, 2, selection(args[2]),
                                readiness.instance());
                        try (var held = readiness.prepare(attempt, () -> attempt, input, List.of(MEMBER),
                                member -> new ByteArrayInputStream(CANONICAL))) {
                            held.evidence(() -> attempt);
                            barrier("READY " + readiness.instance().custody());
                        }
                    }
                    return;
                }
                rebuild.prepare(selection(args[2]), input, List.of(MEMBER), member -> {
                    barrier("DEPLOYMENT_PUBLISHED");
                    throw new IOException("Unexpected restart barrier return");
                }).close();
            }
        }

        private static void barrier(String notification) throws IOException {
            System.out.println(notification);
            try {
                new java.util.concurrent.CountDownLatch(1).await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
        }
    }

    private static String location(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private String publish(DirtyReconciliation queue, String previous, byte[] plugin, long created) throws IOException {
        return pipeline.reconcile(queue, source, NODE, DEPLOYMENT, created, previous,
                Map.of(PAPER, digest(COMMON), PLUGIN, digest(plugin)), Set.of()).orElseThrow().id();
    }

    private DetachedReplica.DeploymentInput transfer() {
        return new DetachedReplica.DeploymentInput(oldId, List.of(currentId), source, CURRENT.length);
    }

    private ContentCatalog catalog() throws IOException {
        return ContentCatalog.open(content, 16, 1024, 4096);
    }

    private DetachedReplica rebuild(ContentCatalog catalog) {
        var limits = new RecoveryHeadroom.Limits(0, 0, 1, 1);
        var budget = new RecoveryHeadroom(content, limits);
        return new DetachedReplica(pipeline, catalog, budget, budget, budget);
    }

    private static Selection selection(String deployment) {
        var head = new CommittedHead(JOURNAL.stream(), JOURNAL.operation(), JOURNAL.epoch(), JOURNAL.tick(),
                MutationCodec.blake3(CANONICAL));
        return new Selection(new RecoveryGeneration(head, deployment), RecoveryMembers.PAPER_SINGLE_CHEST_V1,
                new UUID(3, 3), "minecraft:overworld", "paper-26.3-273/single-chest", List.of(MEMBER));
    }

    private static ByteArrayInputStream journal(Descriptor member) {
        assertEquals(MEMBER, member);
        return new ByteArrayInputStream(CANONICAL);
    }

    private static String digest(byte[] bytes) {
        return HexFormat.of().formatHex(MutationCodec.blake3(bytes));
    }
}
