package com.maticcm.failguard.storage.content;

import static org.junit.jupiter.api.Assertions.*;

import com.maticcm.failguard.storage.CommittedHead;
import com.maticcm.failguard.storage.MutationCodec;
import com.maticcm.failguard.storage.content.ContentCatalog.Blob;
import com.maticcm.failguard.storage.content.ContentCatalog.RecoveryGeneration;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RecoveryGenerationPinTest {
    private static final UUID STREAM = new UUID(3, 5);
    private static final UUID OPERATION = new UUID(7, 11);
    private static final String DEPLOYMENT = "ab".repeat(32);
    private static final byte[] MUTATION_DIGEST = MutationCodec.blake3(new byte[]{23});
    private static final CommittedHead HEAD = new CommittedHead(STREAM, OPERATION, 13, 17, MUTATION_DIGEST);
    private static final RecoveryGeneration GENERATION = new RecoveryGeneration(HEAD, DEPLOYMENT);

    @TempDir Path temp;

    @Test
    void requiresTheWholeHeadAndDeploymentAndRejectsReplacingRetainedMembership() throws IOException {
        try (var catalog = catalog()) {
            var blob = put(catalog, new byte[]{1, 2, 3});
            var different = put(catalog, new byte[]{4, 5, 6});
            catalog.retainRecovery(GENERATION, List.of(blob));
            catalog.retainRecovery(GENERATION, List.of(blob));
            assertThrows(IOException.class, () -> catalog.retainRecovery(GENERATION, List.of(different)));
            for (var selection : List.of(
                    new RecoveryGeneration(new CommittedHead(new UUID(3, 6), OPERATION, 13, 17, MUTATION_DIGEST), DEPLOYMENT),
                    new RecoveryGeneration(new CommittedHead(STREAM, new UUID(7, 12), 13, 17, MUTATION_DIGEST), DEPLOYMENT),
                    new RecoveryGeneration(new CommittedHead(STREAM, OPERATION, 14, 17, MUTATION_DIGEST), DEPLOYMENT),
                    new RecoveryGeneration(new CommittedHead(STREAM, OPERATION, 13, 18, MUTATION_DIGEST), DEPLOYMENT),
                    new RecoveryGeneration(new CommittedHead(STREAM, OPERATION, 13, 17, new byte[32]), DEPLOYMENT),
                    new RecoveryGeneration(HEAD, "ac".repeat(32)))) {
                assertThrows(IOException.class, () -> catalog.pinRecovery(selection));
            }
            assertThrows(IllegalArgumentException.class, () -> new RecoveryGeneration(HEAD, DEPLOYMENT.toUpperCase()));
            assertThrows(IllegalArgumentException.class, () -> new RecoveryGeneration(HEAD, "../deployment"));
            try (var pin = catalog.pinRecovery(GENERATION)) {
                assertEquals(GENERATION, pin.generation());
                assertEquals(Map.of(blob.digest(), blob), pin.members());
                assertThrows(IOException.class, () -> pin.open(different.digest()));
            }
        }
    }

    @Test
    void reopensTheExactGenerationAndPreservesPermanentRetentionAfterTheChildCloses() throws IOException {
        byte[] source = {2, 4, 6};
        Blob member;
        try (var catalog = catalog()) {
            member = put(catalog, source);
            catalog.retainRecovery(GENERATION, List.of(member));
        }
        try (var catalog = catalog();
             var pin = catalog.pinRecovery(new RecoveryGeneration(
                     new CommittedHead(STREAM, OPERATION, 13, 17, MUTATION_DIGEST), DEPLOYMENT))) {
            var child = pin.open(member.digest());
            assertEquals(2, child.read());
            assertThrows(IOException.class, catalog::close);
            pin.close();
            assertThrows(IOException.class, child::read);
            assertThrows(IOException.class, () -> pin.open(member.digest()));
            assertEquals(1, catalog.inspect().references());
            assertEquals(List.of(), catalog.inspect().withoutRecordedReferences());
            try (var second = catalog.pinRecovery(GENERATION);
                 var content = second.open(member.digest())) {
                assertArrayEquals(source, content.readAllBytes());
            }
        }
    }

    @Test
    void rejectsCorruptSameLengthPayloadOnTheTypedRead() throws IOException {
        try (var catalog = catalog()) {
            var blob = put(catalog, new byte[]{1, 2, 3});
            catalog.retainRecovery(GENERATION, List.of(blob));
            Files.write(temp.resolve("blobs").resolve(blob.digest()), new byte[]{3, 2, 1});
            try (var pin = catalog.pinRecovery(GENERATION)) {
                assertThrows(IOException.class, () -> pin.open(blob.digest()));
            }
        }
    }

    private ContentCatalog catalog() throws IOException {
        return ContentCatalog.open(temp.toRealPath(), 8, 24, 128);
    }

    private static Blob put(ContentCatalog catalog, byte[] bytes) throws IOException {
        var blob = new Blob(HexFormat.of().formatHex(MutationCodec.blake3(bytes)), bytes.length);
        catalog.put(blob, new ByteArrayInputStream(bytes));
        return blob;
    }
}
