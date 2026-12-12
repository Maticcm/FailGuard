package com.maticcm.failguard.storage.content;

import static org.junit.jupiter.api.Assertions.*;

import com.maticcm.failguard.storage.CommittedHead;
import com.maticcm.failguard.storage.MutationCodec;
import com.maticcm.failguard.storage.TickMutation;
import com.maticcm.failguard.storage.content.ContentCatalog.Blob;
import com.maticcm.failguard.storage.content.ContentCatalog.RecoveryGeneration;
import com.maticcm.failguard.storage.content.RecoveryMembers.Descriptor;
import com.maticcm.failguard.storage.content.RecoveryMembers.Durability;
import com.maticcm.failguard.storage.content.RecoveryMembers.JournalKey;
import com.maticcm.failguard.storage.content.RecoveryMembers.Selection;
import com.maticcm.failguard.storage.space.RecoveryHeadroom;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RecoveryMembersTest {
    private static final UUID STREAM = new UUID(3, 5);
    private static final UUID WORLD = new UUID(3, 6);
    private static final String DEPLOYMENT = "ab".repeat(32);
    private static final String ADAPTER = "paper-26.3-273/single-chest";
    private static final TickMutation FIRST = new TickMutation(STREAM, new UUID(7, 11), 1, 3, 0, new byte[]{11, 12});
    private static final TickMutation LAST = new TickMutation(STREAM, new UUID(7, 12), 2, 8, 3, new byte[]{13, 14});
    private static final Descriptor PREDECESSOR = descriptor(FIRST);
    private static final Descriptor HEAD = descriptor(LAST);
    private static final Selection SELECTED = select(DEPLOYMENT, WORLD, "minecraft:overworld", ADAPTER,
            List.of(PREDECESSOR, HEAD));

    @TempDir Path temp;

    @Test
    void canonicalIdentityBindsExactMembershipHeadDeploymentAndScope() {
        var reordered = select(DEPLOYMENT, WORLD, SELECTED.dimension(), ADAPTER, List.of(HEAD, PREDECESSOR));
        assertEquals(SELECTED.id(), reordered.id());
        assertEquals(SELECTED.memberSetId(), reordered.memberSetId());
        var alternateStream = new Selection(new RecoveryGeneration(new CommittedHead(new UUID(3, 7),
                LAST.operation(), LAST.epoch(), LAST.tick(), SELECTED.generation().head().digest()), DEPLOYMENT),
                SELECTED.recipe(), WORLD, SELECTED.dimension(), ADAPTER, SELECTED.expected());
        for (Selection different : List.of(
                select("ac".repeat(32), WORLD, SELECTED.dimension(), ADAPTER, SELECTED.expected()),
                select(DEPLOYMENT, new UUID(1, 2), SELECTED.dimension(), ADAPTER, SELECTED.expected()),
                select(DEPLOYMENT, WORLD, "minecraft:the_nether", ADAPTER, SELECTED.expected()),
                select(DEPLOYMENT, WORLD, SELECTED.dimension(), "another-build", SELECTED.expected()),
                alternateStream)) {
            assertEquals(SELECTED.memberSetId(), different.memberSetId());
            assertNotEquals(SELECTED.id(), different.id());
        }
        var truncated = select(DEPLOYMENT, WORLD, SELECTED.dimension(), ADAPTER, List.of(HEAD));
        assertNotEquals(SELECTED.memberSetId(), truncated.memberSetId());
        assertNotEquals(SELECTED.id(), truncated.id());
        assertThrows(IllegalArgumentException.class, () -> new Selection(SELECTED.generation(),
                "paper-single-chest/v2", WORLD, SELECTED.dimension(), ADAPTER, SELECTED.expected()));
        assertThrows(IllegalArgumentException.class, () -> select(DEPLOYMENT, WORLD,
                SELECTED.dimension(), ADAPTER, List.of(PREDECESSOR)));
    }

    @Test
    void validatesOfferBeforeReadingAndRefusesCapacityWithoutPublishing() throws Exception {
        var root = temp.toRealPath();
        try (var catalog = catalog(root)) {
            var extra = new Descriptor(new JournalKey(1, 2, new UUID(7, 10)), PREDECESSOR.blob());
            var wrong = new Descriptor(PREDECESSOR.key(), new Blob("bc".repeat(32), PREDECESSOR.blob().bytes()));
            for (var offered : List.of(List.of(HEAD), List.of(HEAD, PREDECESSOR, extra), List.of(HEAD, wrong))) {
                assertThrows(IOException.class, () -> RecoveryMembers.prepare(catalog, headroom(root),
                        SELECTED, offered, member -> fail("Inexact offer opened a payload")));
            }
            assertThrows(IllegalArgumentException.class, () -> RecoveryMembers.prepare(catalog, headroom(root),
                    SELECTED, List.of(HEAD, PREDECESSOR, PREDECESSOR),
                    member -> fail("Duplicate offer opened a payload")));
            var budget = new RecoveryHeadroom(root, new RecoveryHeadroom.Limits(Long.MAX_VALUE, 0, 1, 1));
            assertThrows(IOException.class, () -> RecoveryMembers.prepare(catalog, budget, SELECTED, SELECTED.expected(),
                    member -> fail("Unadmitted recovery opened a payload")));
            assertEquals(0, catalog.inspect().blobs());
            assertEquals(0, catalog.inspect().references());
        }
    }

    @Test
    void exactBytesKeepTheirPinAndReopenDoesNotClaimNewDurability() throws Exception {
        var root = temp.toRealPath();
        try (var catalog = catalog(root)) {
            var budget = headroom(root);
            try (var background = budget.reserve(RecoveryHeadroom.Work.BACKGROUND, 1).orElseThrow();
                 var verified = prepare(catalog, budget)) {
                assertEquals(1, budget.snapshot().reservations());
                assertEquals(Durability.CATALOG_FILES_FORCED_AND_ATOMICALLY_PUBLISHED, verified.receipt().durability());
                assertEquals(SELECTED.expected(), verified.receipt().observed());
                assertEquals(SELECTED.id(), verified.receipt().selectionId());
                assertEquals(SELECTED.memberSetId(), verified.receipt().memberSetId());
                var input = verified.open(HEAD.key());
                assertArrayEquals(MutationCodec.encode(LAST), input.readAllBytes());
                assertThrows(IOException.class, catalog::close);
                verified.close();
                assertThrows(IOException.class, input::read);
            }
            assertEquals(1, catalog.inspect().references());
            var changedDeployment = select("ac".repeat(32), WORLD, SELECTED.dimension(), ADAPTER, SELECTED.expected());
            assertThrows(IOException.class, () -> RecoveryMembers.reopen(catalog, changedDeployment));
            try (var reopened = RecoveryMembers.reopen(catalog, SELECTED);
                 var input = reopened.open(PREDECESSOR.key())) {
                assertEquals(Durability.VERIFIED_ONLY, reopened.receipt().durability());
                assertArrayEquals(MutationCodec.encode(FIRST), input.readAllBytes());
            }
            try (var reused = RecoveryMembers.prepare(catalog, budget, SELECTED, SELECTED.expected(),
                    member -> fail("Already verified content was requested"))) {
                assertEquals(Durability.CATALOG_FILES_FORCED_AND_ATOMICALLY_PUBLISHED, reused.receipt().durability());
            }
        }
    }

    @Test
    void rejectsWrongJournalKeyBeforeRetentionAndCorruptionOnEveryReopen() throws Exception {
        Path root = temp.toRealPath();
        try (var catalog = catalog(root)) {
            var wrongKey = new Descriptor(new JournalKey(1, 3, new UUID(2, 1)), PREDECESSOR.blob());
            var invalid = select(DEPLOYMENT, WORLD, SELECTED.dimension(), ADAPTER, List.of(wrongKey, HEAD));
            assertThrows(IOException.class, () -> RecoveryMembers.prepare(catalog, headroom(root), invalid,
                    invalid.expected(), member -> new ByteArrayInputStream(MutationCodec.encode(FIRST))));
            assertEquals(0, catalog.inspect().references());
            prepare(catalog, headroom(root)).close();
            for (Descriptor descriptor : SELECTED.expected()) {
                Path blob = root.resolve("blobs").resolve(descriptor.blob().digest());
                byte[] original = Files.readAllBytes(blob);
                byte[] corrupt = original.clone();
                corrupt[corrupt.length - 1] ^= 1;
                Files.write(blob, corrupt);
                assertThrows(IOException.class, () -> RecoveryMembers.reopen(catalog, SELECTED));
                Files.write(blob, original);
            }
            Path reference = root.resolve("refs").resolve(SELECTED.id());
            byte[] corrupt = Files.readAllBytes(reference);
            corrupt[corrupt.length - 1] ^= 1;
            Files.write(reference, corrupt);
            assertThrows(IOException.class, () -> RecoveryMembers.reopen(catalog, SELECTED));
        }
    }

    @Test
    void refusesPersistedReferenceWithMissingOrUnexpectedMembers() throws Exception {
        Path root = temp.toRealPath();
        try (var catalog = catalog(root)) {
            catalog.put(HEAD.blob(), input(HEAD));
            catalog.retain(SELECTED.id(), List.of(HEAD.blob()));
            assertThrows(IOException.class, () -> RecoveryMembers.reopen(catalog, SELECTED));
            var headOnly = select(DEPLOYMENT, WORLD, SELECTED.dimension(), ADAPTER, List.of(HEAD));
            catalog.put(PREDECESSOR.blob(), input(PREDECESSOR));
            catalog.retain(headOnly.id(), SELECTED.expected().stream().map(Descriptor::blob).toList());
            assertThrows(IOException.class, () -> RecoveryMembers.reopen(catalog, headOnly));
        }
    }

    @Test
    void refusesDigestConsistentBrokenParentEdgesDuringPreparationAndReopen() throws Exception {
        Path root = temp.toRealPath();
        var brokenHead = new TickMutation(STREAM, LAST.operation(), LAST.epoch(), LAST.tick(), 5, LAST.payload());
        var brokenDescriptor = descriptor(brokenHead);
        var headId = new CommittedHead(STREAM, brokenHead.operation(), brokenHead.epoch(), brokenHead.tick(),
                MutationCodec.blake3(MutationCodec.encode(brokenHead)));
        var missingInterior = new Selection(new RecoveryGeneration(headId, DEPLOYMENT), SELECTED.recipe(),
                WORLD, SELECTED.dimension(), ADAPTER, List.of(PREDECESSOR, brokenDescriptor));
        var missingGenesis = select(DEPLOYMENT, WORLD, SELECTED.dimension(), ADAPTER, List.of(HEAD));
        try (var catalog = catalog(root)) {
            var genesisError = assertThrows(IOException.class, () -> RecoveryMembers.prepare(catalog, headroom(root),
                    missingGenesis, missingGenesis.expected(), RecoveryMembersTest::input));
            assertTrue(genesisError.getMessage().contains("previous selected sequence"));
            var interiorError = assertThrows(IOException.class, () -> RecoveryMembers.prepare(catalog, headroom(root),
                    missingInterior, missingInterior.expected(), member -> member.equals(PREDECESSOR)
                            ? input(member) : new ByteArrayInputStream(MutationCodec.encode(brokenHead))));
            assertTrue(interiorError.getMessage().contains("previous selected sequence"));
            assertEquals(0, catalog.inspect().references());
            // Seed valid catalog digests and references without the recipe verifier.
            catalog.put(HEAD.blob(), input(HEAD));
            catalog.retain(missingGenesis.id(), List.of(HEAD.blob()));
            catalog.put(brokenDescriptor.blob(), new ByteArrayInputStream(MutationCodec.encode(brokenHead)));
            catalog.retain(missingInterior.id(), List.of(PREDECESSOR.blob(), brokenDescriptor.blob()));
        }
        try (var reopened = catalog(root)) {
            for (var selection : List.of(missingGenesis, missingInterior)) {
                var failure = assertThrows(IOException.class, () -> RecoveryMembers.reopen(reopened, selection));
                assertTrue(failure.getMessage().contains("previous selected sequence"));
            }
        }
    }

    @Test
    void interruptedPreparationReusesVerifiedBytesAndIndependentProcessReopensPublishedGeneration() throws Exception {
        Path root = temp.toRealPath();
        killAtBarrier(root, "partial");
        try (var catalog = catalog(root)) {
            assertEquals(List.of(PREDECESSOR.blob()), catalog.inspect().withoutRecordedReferences());
            assertThrows(IOException.class, () -> RecoveryMembers.reopen(catalog, SELECTED));
        }
        killAtBarrier(root, "published");
        var reader = child(root, "reopen");
        try {
            assertTrue(reader.waitFor(15, TimeUnit.SECONDS));
            String output = new String(reader.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(0, reader.exitValue(), output);
            assertEquals("VERIFIED", output.strip());
        } finally {
            if (reader.isAlive()) {
                reader.destroyForcibly();
                assertTrue(reader.waitFor(10, TimeUnit.SECONDS));
            }
        }
    }

    private static void killAtBarrier(Path root, String mode) throws Exception {
        var writer = child(root, mode);
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(15), () ->
                    assertEquals("BARRIER", writer.inputReader().readLine()));
        } finally {
            writer.destroyForcibly();
            assertTrue(writer.waitFor(10, TimeUnit.SECONDS));
        }
    }

    private static Process child(Path root, String mode) throws Exception {
        String classpath = String.join(java.io.File.pathSeparator,
                location(RecoveryMembersTest.class), location(RecoveryMembers.class),
                location(org.bouncycastle.crypto.digests.Blake3Digest.class));
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, Worker.class.getName(), root.toString(), mode).redirectErrorStream(true).start();
    }

    private static String location(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    public static final class Worker {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]);
            String mode = args[1];
            try (var catalog = catalog(root)) {
                if (mode.equals("reopen")) {
                    try (var verified = RecoveryMembers.reopen(catalog, SELECTED);
                         var first = verified.open(PREDECESSOR.key());
                         var last = verified.open(HEAD.key())) {
                        if (verified.receipt().durability() != Durability.VERIFIED_ONLY
                                || !FIRST.equals(MutationCodec.decode(first.readAllBytes()))
                                || !LAST.equals(MutationCodec.decode(last.readAllBytes()))) {
                            throw new IOException("Unexpected persisted recovery generation");
                        }
                        System.out.println("VERIFIED");
                    }
                    return;
                }
                try (var verified = RecoveryMembers.prepare(catalog, headroom(root), SELECTED, SELECTED.expected(),
                        member -> {
                            if (mode.equals("partial") && member.equals(HEAD)) {
                                barrier();
                            }
                            if (mode.equals("published") && member.equals(PREDECESSOR)) {
                                throw new IOException("Previously published predecessor was requested again");
                            }
                            return input(member);
                        })) {
                    barrier();
                }
            }
        }

        private static void barrier() throws IOException {
            System.out.println("BARRIER");
            try {
                new java.util.concurrent.CountDownLatch(1).await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
        }
    }

    private static RecoveryMembers.Verified prepare(ContentCatalog catalog, RecoveryHeadroom budget) throws IOException {
        return RecoveryMembers.prepare(catalog, budget, SELECTED, SELECTED.expected(), RecoveryMembersTest::input);
    }

    private static ByteArrayInputStream input(Descriptor member) {
        return new ByteArrayInputStream(MutationCodec.encode(member.equals(HEAD) ? LAST : FIRST));
    }

    private static RecoveryHeadroom headroom(Path root) {
        return new RecoveryHeadroom(root, new RecoveryHeadroom.Limits(0, 64, 2, 1));
    }

    private static ContentCatalog catalog(Path root) throws IOException {
        return ContentCatalog.open(root, 16, 1024, 4096);
    }

    private static Selection select(String deployment, UUID world, String dimension, String adapter,
                                    List<Descriptor> members) {
        var head = new CommittedHead(STREAM, LAST.operation(), LAST.epoch(), LAST.tick(),
                MutationCodec.blake3(MutationCodec.encode(LAST)));
        return new Selection(new RecoveryGeneration(head, deployment), RecoveryMembers.PAPER_SINGLE_CHEST_V1,
                world, dimension, adapter, members);
    }

    private static Descriptor descriptor(TickMutation mutation) {
        byte[] bytes = MutationCodec.encode(mutation);
        return new Descriptor(new JournalKey(mutation.epoch(), mutation.tick(), mutation.operation()),
                new Blob(HexFormat.of().formatHex(MutationCodec.blake3(bytes)), bytes.length));
    }
}
