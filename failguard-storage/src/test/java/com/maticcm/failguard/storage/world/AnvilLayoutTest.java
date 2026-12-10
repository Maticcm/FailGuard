package com.maticcm.failguard.storage.world;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AnvilLayoutTest {
    private static final int SECTOR = 4096;
    @TempDir Path temp;

    @Test
    void reportsNegativeCoordinatesAndExternalSidecarsAcrossStorageDirectories() throws IOException {
        for (String kind : List.of("region", "entities", "poi")) {
            Path directory = Files.createDirectory(temp.resolve(kind));
            byte[] region = new byte[4 * SECTOR];
            ByteBuffer data = ByteBuffer.wrap(region);
            // First location points to a later sector than the final location.
            data.putInt(0, 0x301);
            data.putInt(SECTOR, -1);
            data.putInt(SECTOR * 3, 5);
            data.put(SECTOR * 3 + 4, (byte) 2);
            data.putInt(4 * 1023, 0x201);
            data.putInt(SECTOR + 4 * 1023, 8);
            data.putInt(SECTOR * 2, 1);
            data.put(SECTOR * 2 + 4, (byte) 132);
            Files.write(directory.resolve("r.-2.3.mca"), region);
            Files.write(directory.resolve("c.-33.127.mcc"), new byte[] {11, 12, 13});
            var observed = AnvilLayout.read(directory, -2, 3, region.length, 3);
            assertEquals(-2, observed.x());
            assertEquals(3, observed.z());
            assertEquals(region.length, observed.size());
            assertEquals(List.of(
                    new AnvilLayout.Chunk(-64, 96, 4_294_967_295L, 3, 1,
                            AnvilLayout.Compression.ZLIB, 4, null),
                    new AnvilLayout.Chunk(-33, 127, 8, 2, 1,
                            AnvilLayout.Compression.LZ4, 3, "c.-33.127.mcc")), observed.chunks());
            assertThrows(UnsupportedOperationException.class, () -> observed.chunks().clear());
        }
    }

    @Test
    void rejectsTruncatedAndOutOfBoundsRegions() throws IOException {
        Path path = temp.resolve("r.0.0.mca");
        for (int length : new int[] {0, 1, 2 * SECTOR - 1, 2 * SECTOR + 1}) {
            Files.write(path, new byte[length]);
            assertThrows(IOException.class, this::read);
        }
        Files.write(path, new byte[2 * SECTOR]);
        assertTrue(read().chunks().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> AnvilLayout.read(temp, 0, 0, SECTOR, 100));
        assertThrows(ArithmeticException.class, () -> AnvilLayout.read(temp, Integer.MAX_VALUE, 0, 2 * SECTOR, 100));
        Files.write(path, new byte[5 * SECTOR]);
        assertThrows(IOException.class, this::read);
    }

    @Test
    void rejectsInvalidLocationsAndOverlappingExtents() throws IOException {
        for (int location : new int[] {0x001, 0x101, 0x200, 0x202, 0xffffff01}) {
            byte[] data = oneChunk(2, 1, 2);
            ByteBuffer.wrap(data).putInt(0, location);
            Files.write(temp.resolve("r.0.0.mca"), data);
            assertThrows(IOException.class, this::read);
        }
        byte[] overlap = oneChunk(2, 1, 2);
        ByteBuffer.wrap(overlap).putInt(4, 0x201);
        Files.write(temp.resolve("r.0.0.mca"), overlap);
        var failure = assertThrows(IOException.class, this::read);
        assertTrue(failure.getMessage().contains("overlap"));
    }

    @Test
    void rejectsInvalidLengthsAndUnsupportedCompression() throws IOException {
        for (int length : new int[] {-1, 0, 1, SECTOR - 3, Integer.MAX_VALUE}) {
            Files.write(temp.resolve("r.0.0.mca"), oneChunk(length, 1, 2));
            assertThrows(IOException.class, this::read);
        }
        Files.write(temp.resolve("r.0.0.mca"), oneChunk(2, 1, 127));
        assertThrows(IOException.class, this::read);
        Files.write(temp.resolve("r.0.0.mca"), oneChunk(2, 1, 130));
        assertThrows(IOException.class, this::read);
    }

    @Test
    void rejectsMissingEmptyOversizedAndLinkedSidecars() throws IOException {
        Files.write(temp.resolve("r.0.0.mca"), oneChunk(1, 1, 130));
        assertThrows(IOException.class, this::read);
        Path sidecar = Files.createFile(temp.resolve("c.0.0.mcc"));
        assertThrows(IOException.class, this::read);
        Files.write(sidecar, new byte[101]);
        assertThrows(IOException.class, this::read);
        Files.delete(sidecar);
        Path unrelated = Files.write(temp.resolve("payload"), new byte[10]);
        try {
            Files.createSymbolicLink(sidecar, unrelated);
        } catch (IOException | UnsupportedOperationException unsupported) {
            Assumptions.abort("Symbolic links unavailable");
        }
        assertThrows(IOException.class, this::read);
    }

    @Test
    void acceptsUnpaddedFinalSectorOnlyWhenTheExactPayloadIsPresent() throws IOException {
        byte[] paddedRegion = oneChunk(8, 1, 2);
        int exactLength = 2 * SECTOR + Integer.BYTES + 8;
        Path file = Files.write(temp.resolve("r.0.0.mca"), Arrays.copyOf(paddedRegion, exactLength));
        var observed = read();
        assertEquals(exactLength, observed.size());
        assertEquals(7, observed.chunks().getFirst().payloadBytes());
        assertEquals(1, observed.chunks().getFirst().sectors());

        Files.write(file, Arrays.copyOf(paddedRegion, exactLength - 1));
        var error = assertThrows(IOException.class, this::read);
        assertTrue(error.getMessage().contains("beyond the physical file"));
    }

    @Test
    void readsSparseHighOffsetsUnderExplicitLimit() throws IOException {
        int first = 32_767;
        long length = ((long) first + 1) * SECTOR;
        Path path = temp.resolve("r.0.0.mca");
        try (FileChannel file = FileChannel.open(path, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, StandardOpenOption.SPARSE)) {
            write(file, 0, ByteBuffer.allocate(4).putInt(first << 8 | 1).flip());
            write(file, (long) first * SECTOR, ByteBuffer.allocate(6).putInt(2).put((byte) 3).put((byte) 9).flip());
            write(file, length - 1, ByteBuffer.wrap(new byte[1]));
        }
        var observed = AnvilLayout.read(temp, 0, 0, length, 100);
        assertEquals(first, observed.chunks().getFirst().firstSector());
        assertEquals(1, observed.chunks().getFirst().payloadBytes());
        assertThrows(IOException.class, () -> AnvilLayout.read(temp, 0, 0, length - 1, 100));
    }

    @Test
    void checksPinnedPaperExtendedExtentBeforeAcceptingNeighboringChunks() throws IOException {
        int length = 255 * SECTOR;
        byte[] bytes = new byte[258 * SECTOR];
        ByteBuffer data = ByteBuffer.wrap(bytes);
        data.putInt(0, 0x2ff);
        data.putInt(2 * SECTOR, length);
        data.put(2 * SECTOR + 4, (byte) 3);
        Path file = Files.write(temp.resolve("r.0.0.mca"), bytes);
        var observed = AnvilLayout.read(temp, 0, 0, bytes.length, 100);
        assertEquals(256, observed.chunks().getFirst().sectors());
        assertEquals(length - 1, observed.chunks().getFirst().payloadBytes());

        data.putInt(4, 257 << 8 | 1);
        Files.write(file, bytes);
        var overlap = assertThrows(IOException.class,
                () -> AnvilLayout.read(temp, 0, 0, bytes.length, 100));
        assertTrue(overlap.getMessage().contains("overlap"));

        data.putInt(4, 0);
        data.putInt(2 * SECTOR, Integer.MAX_VALUE);
        Files.write(file, bytes);
        assertThrows(IOException.class, () -> AnvilLayout.read(temp, 0, 0, bytes.length, 100));
    }

    private AnvilLayout.Region read() throws IOException {
        return AnvilLayout.read(temp, 0, 0, 4L * SECTOR, 100);
    }

    private static byte[] oneChunk(int length, int count, int compression) {
        byte[] bytes = new byte[(2 + count) * SECTOR];
        ByteBuffer.wrap(bytes).putInt(0, 2 << 8 | count).putInt(SECTOR * 2, length)
                .put(SECTOR * 2 + 4, (byte) compression);
        return bytes;
    }

    private static void write(FileChannel file, long position, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            position += file.write(buffer, position);
        }
    }
}
