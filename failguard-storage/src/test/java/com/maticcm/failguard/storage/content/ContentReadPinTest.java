package com.maticcm.failguard.storage.content;

import static org.junit.jupiter.api.Assertions.*;

import com.maticcm.failguard.storage.MutationCodec;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ContentReadPinTest {
    @TempDir Path temp;
    private static final String RETAINED = "a".repeat(64);

    @BeforeEach
    void usePhysicalFixtureDirectory() throws IOException {
        temp = temp.toRealPath();
    }

    @Test
    void closingOnePinInvalidatesItsChildrenBeforeCatalogCustodyCanEnd() throws IOException {
        byte[] source = {1, 2, 3};
        var blob = blob(source);
        try (var catalog = ContentCatalog.open(temp, 4, 8, 24)) {
            catalog.put(blob, new ByteArrayInputStream(source));
            catalog.retain(RETAINED, List.of(blob));
            try (var pin = catalog.pin(RETAINED); var independent = catalog.pin(RETAINED)) {
                assertEquals(RETAINED, pin.referenceId());
                assertEquals(Map.of(blob.digest(), blob), pin.members());
                assertThrows(UnsupportedOperationException.class, () -> pin.members().clear());
                assertThrows(IOException.class, () -> pin.open("b".repeat(64)));
                assertThrows(IOException.class, catalog::close);
                var stream = pin.open(blob.digest());
                assertEquals(1, stream.read());
                pin.close();
                assertThrows(IOException.class, stream::read);
                assertThrows(IOException.class, () -> pin.open(blob.digest()));
                try (var sibling = independent.open(blob.digest())) {
                    assertArrayEquals(source, sibling.readAllBytes());
                }
            }
            assertEquals(1, catalog.inspect().references());
        }
    }

    @Test
    void boundsConcurrentReadsAndRejectsChangedBytesBeforeReturningAStream() throws IOException {
        byte[] source = {9};
        var blob = blob(source);
        try (var catalog = ContentCatalog.open(temp, 4, 8, 24)) {
            catalog.put(blob, new ByteArrayInputStream(source));
            catalog.retain(RETAINED, List.of(blob));
            try (var pin = catalog.pin(RETAINED)) {
                var open = new ArrayList<InputStream>();
                for (int i = 0; i < 64; i++) {
                    open.add(pin.open(blob.digest()));
                }
                assertThrows(IOException.class, () -> pin.open(blob.digest()));
                open.getFirst().close();
                try (var recovered = pin.open(blob.digest())) {
                    assertEquals(9, recovered.read());
                }
            }
            Files.write(temp.resolve("blobs").resolve(blob.digest()), new byte[] {7});
            try (var pin = catalog.pin(RETAINED)) {
                assertThrows(IOException.class, () -> pin.open(blob.digest()));
            }
        }
    }

    private static ContentCatalog.Blob blob(byte[] bytes) {
        return new ContentCatalog.Blob(HexFormat.of().formatHex(MutationCodec.blake3(bytes)), bytes.length);
    }
}
