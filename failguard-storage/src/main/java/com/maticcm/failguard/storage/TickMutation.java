package com.maticcm.failguard.storage;

import java.util.Objects;
import java.util.UUID;

/** A single consistency group's immutable after-image. The parent is the last committed tick. */
public record TickMutation(UUID stream, UUID operation, long epoch, long tick, long parent, byte[] payload) {
    public static final int MAX_PAYLOAD_BYTES = 1024 * 1024;

    public TickMutation {
        Objects.requireNonNull(stream);
        Objects.requireNonNull(operation);
        Objects.requireNonNull(payload);
        if (epoch <= 0 || parent < 0 || tick <= parent) {
            throw new IllegalArgumentException("Invalid epoch or tick lineage");
        }
        if (payload.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Mutation exceeds payload limit");
        }
        payload = payload.clone();
    }

    @Override
    public byte[] payload() {
        return payload.clone();
    }

    public int payloadLength() {
        return payload.length;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof TickMutation mutation
                && stream.equals(mutation.stream) && operation.equals(mutation.operation)
                && epoch == mutation.epoch && tick == mutation.tick && parent == mutation.parent
                && java.util.Arrays.equals(payload, mutation.payload);
    }

    @Override
    public int hashCode() {
        return 31 * Objects.hash(stream, operation, epoch, tick, parent) + java.util.Arrays.hashCode(payload);
    }
}
