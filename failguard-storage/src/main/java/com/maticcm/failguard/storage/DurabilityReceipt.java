package com.maticcm.failguard.storage;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Objects;

/** Proof from the configured standby; the signed body is specific to the prepared record. */
public record DurabilityReceipt(byte[] digest, byte[] signature) {
    public static final int DIGEST_BYTES = 32;
    public static final int SIGNATURE_BYTES = 64;
    private static final int PROTOCOL = 0x46475231; // FGR1

    public DurabilityReceipt {
        Objects.requireNonNull(digest);
        Objects.requireNonNull(signature);
        if (digest.length != DIGEST_BYTES || signature.length != SIGNATURE_BYTES) {
            throw new IllegalArgumentException("Invalid receipt length");
        }
        digest = digest.clone();
        signature = signature.clone();
    }

    @Override
    public byte[] digest() {
        return digest.clone();
    }

    @Override
    public byte[] signature() {
        return signature.clone();
    }

    /** The caller must pass the outcome of a successful journal prepare for this mutation. */
    static DurabilityReceipt sign(TickMutation mutation, PrivateKey key) throws GeneralSecurityException {
        byte[] digest = digestOf(mutation);
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(key);
        signer.update(body(mutation, digest));
        return new DurabilityReceipt(digest, signer.sign());
    }

    public boolean verifies(TickMutation expected, PublicKey standby) throws GeneralSecurityException {
        if (!MessageDigest.isEqual(digest, digestOf(expected))) {
            return false;
        }
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(standby);
        verifier.update(body(expected, digest));
        return verifier.verify(signature);
    }

    public static byte[] digestOf(TickMutation mutation) {
        return MutationCodec.blake3(MutationCodec.encode(mutation));
    }

    private static byte[] body(TickMutation mutation, byte[] digest) {
        var data = ByteBuffer.allocate(4 + 16 + 16 + 3 * Long.BYTES + DIGEST_BYTES);
        data.putInt(PROTOCOL);
        MutationCodec.putId(data, mutation.stream());
        MutationCodec.putId(data, mutation.operation());
        return data.putLong(mutation.epoch()).putLong(mutation.tick()).putLong(mutation.parent())
                .put(digest).array();
    }
}
