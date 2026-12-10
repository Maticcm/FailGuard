package com.maticcm.failguard.storage.sync;

import static org.junit.jupiter.api.Assertions.*;

import com.maticcm.failguard.storage.MutationCodec;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StableFileHashTest {
    @TempDir Path temp;

    @Test
    void matchesPublishedBlake3VectorsAndHashesAcrossBufferBoundaries() throws IOException {
        var path = new ArtifactPath("file.bin");
        Path file = temp.resolve(path.value());
        Files.createFile(file);
        assertEquals("af1349b9f5f9a1a6a0404dea36dcc9499bcb25c9adc112b7cc9a93cae41f3262",
                StableFileHash.observe(temp, path, 0).digest());
        Files.writeString(file, "abc");
        assertEquals("6437b3ac38465133ffb63b75273a8db548c558465d79db03fd359c6cd5bd9d85",
                StableFileHash.observe(temp, path, 3).digest());

        byte[] bytes = new byte[3 * 65536 + 1];
        new Random(4902).nextBytes(bytes);
        Files.write(file, bytes);
        var observation = StableFileHash.observe(temp, path, bytes.length);
        assertEquals(bytes.length, observation.size());
        assertEquals(HexFormat.of().formatHex(MutationCodec.blake3(bytes)), observation.digest());
        assertThrows(IOException.class, () -> StableFileHash.observe(temp, path, bytes.length - 1));
    }

    @Test
    void rejectsRealSameSizeWriteWithOriginalTimestampBetweenPasses() throws IOException {
        Path file = Files.writeString(temp.resolve("file.bin"), "one");
        var modified = Files.getLastModifiedTime(file);
        try (var source = Files.newByteChannel(file, StandardOpenOption.READ);
                var writable = Files.newByteChannel(file, StandardOpenOption.WRITE)) {
            var rewritesOnRewind = new SeekableByteChannel() {
                @Override public int read(ByteBuffer buffer) throws IOException {
                    return source.read(buffer);
                }

                @Override public SeekableByteChannel position(long position) throws IOException {
                    assertEquals(0, position);
                    assertEquals(3, writable.write(ByteBuffer.wrap(new byte[] {'t', 'w', 'o'})));
                    Files.setLastModifiedTime(file, modified);
                    source.position(position);
                    return this;
                }

                @Override public boolean isOpen() { return source.isOpen(); }
                @Override public void close() throws IOException { source.close(); }
                @Override public long position() throws IOException { return source.position(); }
                @Override public long size() throws IOException { return source.size(); }
                @Override public int write(ByteBuffer buffer) { throw new UnsupportedOperationException(); }
                @Override public SeekableByteChannel truncate(long size) { throw new UnsupportedOperationException(); }
            };
            assertThrows(IOException.class, () -> StableFileHash.readTwice(rewritesOnRewind, 3));
        }
        assertEquals("two", Files.readString(file));
        assertEquals(modified, Files.getLastModifiedTime(file));
        assertEquals(3, Files.size(file));
    }

    @Test
    void rejectsTruncatedSnapshotsAndHonorsInterruption() throws IOException {
        Path file = Files.writeString(temp.resolve("file.bin"), "abc");
        try (var channel = Files.newByteChannel(file)) {
            assertThrows(IOException.class, () -> StableFileHash.readTwice(channel, 4));
            channel.position(0);
            Thread.currentThread().interrupt();
            try {
                assertThrows(InterruptedIOException.class, () -> StableFileHash.readTwice(channel, 3));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
    }
}
