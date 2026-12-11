package com.maticcm.failguard.storage;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/** Immutable identity of a decided checkpoint. Acquiring a reference does not pin or authorize it. */
public record CommittedHead(UUID stream, UUID operation, long epoch, long tick, byte[] digest) {
    public CommittedHead {
        Objects.requireNonNull(stream);
        Objects.requireNonNull(operation);
        Objects.requireNonNull(digest);
        if (epoch <= 0 || tick <= 0 || digest.length != DurabilityReceipt.DIGEST_BYTES) {
            throw new IllegalArgumentException("Invalid committed head identity");
        }
        digest = digest.clone();
    }

    @Override
    public byte[] digest() {
        return digest.clone();
    }

    /** Computes the mutation digest and belongs on a worker for large records. */
    public boolean matches(TickMutation mutation) {
        return stream.equals(mutation.stream()) && operation.equals(mutation.operation())
                && epoch == mutation.epoch() && tick == mutation.tick()
                && MessageDigest.isEqual(digest, DurabilityReceipt.digestOf(mutation));
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof CommittedHead head && stream.equals(head.stream) && operation.equals(head.operation)
                && epoch == head.epoch && tick == head.tick && Arrays.equals(digest, head.digest);
    }

    @Override
    public int hashCode() {
        return 31 * Objects.hash(stream, operation, epoch, tick) + Arrays.hashCode(digest);
    }
}
