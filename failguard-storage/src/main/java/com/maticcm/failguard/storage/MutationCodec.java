package com.maticcm.failguard.storage;

import java.nio.ByteBuffer;
import java.util.UUID;
import org.bouncycastle.crypto.digests.Blake3Digest;

/** Version 1, big endian. UUIDs are ordered most-significant bits first. */
public final class MutationCodec {
    private static final int VERSION = 1;
    private static final int HEADER_BYTES = 64;
    static final int MAX_BYTES = HEADER_BYTES + TickMutation.MAX_PAYLOAD_BYTES;
    static final int HASH_BYTES = 32;

    private MutationCodec() {
    }

    public static byte[] encode(TickMutation mutation) {
        var buffer = ByteBuffer.allocate(HEADER_BYTES + mutation.payloadLength());
        buffer.putInt(VERSION);
        putId(buffer, mutation.stream());
        putId(buffer, mutation.operation());
        buffer.putLong(mutation.epoch()).putLong(mutation.tick()).putLong(mutation.parent());
        buffer.putInt(mutation.payloadLength()).put(mutation.payload());
        return buffer.array();
    }

    public static TickMutation decode(byte[] bytes) {
        if (bytes.length < HEADER_BYTES || bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException("Invalid mutation size");
        }
        var buffer = ByteBuffer.wrap(bytes);
        if (buffer.getInt() != VERSION) {
            throw new IllegalArgumentException("Unsupported mutation version");
        }
        UUID stream = getId(buffer);
        UUID operation = getId(buffer);
        long epoch = buffer.getLong();
        long tick = buffer.getLong();
        long parent = buffer.getLong();
        int length = buffer.getInt();
        if (length != buffer.remaining()) {
            throw new IllegalArgumentException("Mutation length mismatch");
        }
        byte[] payload = new byte[length];
        buffer.get(payload);
        return new TickMutation(stream, operation, epoch, tick, parent, payload);
    }

    public static byte[] blake3(byte[] bytes) {
        var digest = new Blake3Digest();
        digest.update(bytes, 0, bytes.length);
        byte[] result = new byte[HASH_BYTES];
        digest.doFinal(result, 0);
        return result;
    }

    static void putId(ByteBuffer buffer, UUID id) {
        buffer.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
    }

    static UUID getId(ByteBuffer buffer) {
        return new UUID(buffer.getLong(), buffer.getLong());
    }
}
