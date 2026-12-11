package com.maticcm.failguard.storage.content;

import static org.junit.jupiter.api.Assertions.*;

import com.maticcm.failguard.storage.CommittedHead;
import com.maticcm.failguard.storage.MutationCodec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import com.maticcm.failguard.storage.fs.LockProbe;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ContentCatalogTest {
    private static final ContentCatalog.RecoveryGeneration RECOVERY = new ContentCatalog.RecoveryGeneration(
            new CommittedHead(new UUID(1, 2), new UUID(3, 4), 5, 6, MutationCodec.blake3(new byte[]{7})),
            "3".repeat(64));

    @TempDir Path temp;

    @BeforeEach
    void usePhysicalFixtureDirectory() throws IOException {
        temp = temp.toRealPath();
    }

    @Test
    void rejectedSameJvmOpenPreservesCustodyAgainstAnIndependentProcess() throws Exception {
        try (var owner = open()) {
            assertThrows(IOException.class, () -> open());
            var probe = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", location(LockProbe.class), LockProbe.class.getName(),
                    temp.resolve("catalog.lock").toString()).redirectErrorStream(true).start();
            try {
                assertTrue(probe.waitFor(10, TimeUnit.SECONDS));
                assertEquals(0, probe.exitValue());
                assertEquals("HELD", probe.inputReader().readLine());
            } finally {
                probe.destroyForcibly();
            }
        }
    }

    @Test
    void reusesOnePhysicalObjectAcrossTwoRetainedGenerations() throws Exception {
        byte[] source = {1, 2, 3};
        var blob = blob(source);
        var unused = blob(new byte[] {4});
        String reference = "1".repeat(64);
        try (var catalog = open(); var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { catalog.put(blob, new ByteArrayInputStream(source)); return true; });
            var b = pool.submit(() -> { catalog.put(blob, new ByteArrayInputStream(source)); return true; });
            assertTrue(a.get(10, TimeUnit.SECONDS));
            assertTrue(b.get(10, TimeUnit.SECONDS));
            catalog.put(blob, new InputStream() {
                @Override public int read() {
                    throw new AssertionError("Content already exists and should be reused");
                }
            });
            catalog.put(unused, new ByteArrayInputStream(new byte[] {4}));
            catalog.retain(reference, List.of(blob, blob));
            catalog.retain("2".repeat(64), List.of(blob));
        }
        try (var reopened = open()) {
            assertTrue(reopened.containsVerified(blob));
            assertEquals(new ContentCatalog.Accounting(4, 2, 2, List.of(unused)), reopened.inspect());
            var received = new ByteArrayOutputStream();
            reopened.copyVerified(blob, received);
            assertArrayEquals(source, received.toByteArray());
            reopened.retain(reference, List.of(blob));
            assertThrows(IOException.class, () -> reopened.retain(reference, List.of(unused)));
        }
    }

    @Test
    void rejectsPoisonedContentAndAlteredReferenceMembership() throws IOException {
        var a = blob(new byte[] {1});
        var b = blob(new byte[] {2});
        String reference = "1".repeat(64);
        try (var catalog = open()) {
            assertThrows(IOException.class, () -> catalog.put(a, new ByteArrayInputStream(new byte[] {2})));
            assertFalse(catalog.containsVerified(a));
            catalog.put(a, new ByteArrayInputStream(new byte[] {1}));
            catalog.put(b, new ByteArrayInputStream(new byte[] {2}));
            catalog.retain(reference, List.of(a));
            var record = temp.resolve("refs").resolve(reference);
            byte[] altered = Files.readAllBytes(record);
            System.arraycopy(HexFormat.of().parseHex(b.digest()), 0, altered, 40, 32);
            Files.write(record, altered);
            assertThrows(IOException.class, catalog::inspect);
            Files.write(temp.resolve("blobs").resolve(a.digest()), new byte[] {8});
            var destination = new ByteArrayOutputStream();
            assertThrows(IOException.class, () -> catalog.copyVerified(a, destination));
            assertEquals(0, destination.size());
        }
    }

    @Test
    void blocksCompetingOwnersAndRespectsPayloadAndObjectBudgets() throws IOException {
        try (var catalog = ContentCatalog.open(temp, 2, 2, 2)) {
            assertThrows(IOException.class, this::open);
            var first = blob(new byte[] {1, 2});
            catalog.put(first, new ByteArrayInputStream(new byte[] {1, 2}));
            assertThrows(IOException.class, () -> catalog.put(blob(new byte[] {3}), new ByteArrayInputStream(new byte[] {3})));
            catalog.put(blob(new byte[0]), InputStream.nullInputStream());
            catalog.retain("1".repeat(64), List.of(first));
            catalog.retain("2".repeat(64), List.of(first));
            assertThrows(IOException.class, () -> catalog.retain("3".repeat(64), List.of(first)));
            Files.delete(temp.resolve("blobs").resolve(first.digest()));
            assertThrows(IOException.class, catalog::inspect);
        }
    }

    @Test
    void abruptProcessDeathPreservesBlobsAndPublishedReferences() throws Exception {
        byte[] source = {1, 2, 3};
        var expected = blob(source);
        for (String phase : List.of("object", "reference")) {
            Path root = Files.createDirectory(temp.resolve(phase));
            String classpath = String.join(java.io.File.pathSeparator,
                    location(CrashFixture.class), location(ContentCatalog.class),
                    location(org.bouncycastle.crypto.digests.Blake3Digest.class));
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", classpath, CrashFixture.class.getName(), root.toString(), phase)
                    .redirectErrorStream(true).start();
            try {
                assertTimeoutPreemptively(Duration.ofSeconds(15), () ->
                        assertEquals("BARRIER", process.inputReader().readLine()));
            } finally {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            }
            try (var reopened = ContentCatalog.open(root, 16, 16, 64)) {
                assertTrue(reopened.containsVerified(expected));
                boolean retained = phase.equals("reference");
                assertEquals(retained ? 1 : 0, reopened.inspect().references());
                assertEquals(retained ? List.of() : List.of(expected), reopened.inspect().withoutRecordedReferences());
                if (!retained) {
                    assertThrows(IOException.class, () -> reopened.pinRecovery(RECOVERY));
                    reopened.retainRecovery(RECOVERY, List.of(expected));
                }
                try (var pin = reopened.pinRecovery(RECOVERY);
                     var payload = pin.open(expected.digest())) {
                    assertEquals(RECOVERY, pin.generation());
                    assertArrayEquals(source, payload.readAllBytes());
                }
                assertEquals(1, reopened.inspect().references());
                assertTrue(reopened.inspect().withoutRecordedReferences().isEmpty());
            }
        }
    }

    private static String location(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    public static final class CrashFixture {
        public static void main(String[] args) throws Exception {
            byte[] source = {1, 2, 3};
            var expected = blob(source);
            try (var catalog = ContentCatalog.open(Path.of(args[0]), 16, 16, 64)) {
                catalog.put(expected, new ByteArrayInputStream(source));
                if (args[1].equals("reference")) {
                    catalog.retainRecovery(RECOVERY, List.of(expected));
                }
                System.out.println("BARRIER");
                System.out.flush();
                new CountDownLatch(1).await();
            }
        }
    }

    private ContentCatalog open() throws IOException {
        return ContentCatalog.open(temp, 16, 16, 64);
    }

    private static ContentCatalog.Blob blob(byte[] bytes) {
        return new ContentCatalog.Blob(HexFormat.of().formatHex(MutationCodec.blake3(bytes)), bytes.length);
    }
}
