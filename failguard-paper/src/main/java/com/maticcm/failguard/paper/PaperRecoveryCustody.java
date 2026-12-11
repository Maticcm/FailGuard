package com.maticcm.failguard.paper;

import com.maticcm.failguard.storage.CommittedHead;
import com.maticcm.failguard.storage.MutationCodec;
import com.maticcm.failguard.storage.TickMutation;
import com.maticcm.failguard.storage.content.ContentCatalog;
import com.maticcm.failguard.storage.content.ContentCatalog.Blob;
import com.maticcm.failguard.storage.content.ContentCatalog.RecoveryGeneration;
import com.maticcm.failguard.storage.content.ContentCatalog.RecoveryPin;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Holds the local catalog pin for the complete, verified native mutation lineage. */
final class PaperRecoveryCustody implements AutoCloseable {
    private final RecoveryPin pin;
    private final RecoveryGeneration generation;
    private final Map<String, Blob> required;

    private PaperRecoveryCustody(RecoveryPin pin, RecoveryGeneration generation, Map<String, Blob> required) {
        this.pin = pin;
        this.generation = generation;
        this.required = Map.copyOf(required);
    }

    static PaperRecoveryCustody retain(ContentCatalog catalog, CommittedHead head, String deployment,
                                       List<TickMutation> lineage) throws IOException {
        var required = new LinkedHashMap<String, Blob>();
        for (var mutation : lineage) {
            byte[] encoded = MutationCodec.encode(mutation);
            String digest = HexFormat.of().formatHex(MutationCodec.blake3(encoded));
            var blob = new Blob(digest, encoded.length);
            if (required.putIfAbsent(digest, blob) != null) {
                throw new IOException("Recovery lineage contains a duplicate member");
            }
            catalog.put(blob, new ByteArrayInputStream(encoded));
        }
        var generation = new RecoveryGeneration(head, deployment);
        catalog.retainRecovery(generation, required.values());
        return new PaperRecoveryCustody(catalog.pinRecovery(generation), generation, required);
    }

    TickMutation verifyAndReadHead() throws IOException {
        if (!generation.equals(pin.generation()) || !required.equals(pin.members())) {
            throw new IOException("Pinned recovery generation differs from its required lineage");
        }
        String headDigest = HexFormat.of().formatHex(generation.head().digest());
        TickMutation head = null;
        for (var member : required.values()) {
            try (var input = pin.open(member.digest())) {
                // Opening verifies length and digest. Restore only from the pinned head.
                if (headDigest.equals(member.digest())) {
                    head = MutationCodec.decode(input.readAllBytes());
                }
            }
        }
        if (head == null || !generation.head().matches(head)) {
            throw new IOException("Pinned recovery generation is missing its exact committed head");
        }
        return head;
    }

    @Override
    public void close() throws IOException {
        pin.close();
    }
}
