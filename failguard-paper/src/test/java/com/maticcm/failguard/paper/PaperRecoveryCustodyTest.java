package com.maticcm.failguard.paper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.maticcm.failguard.storage.CommittedHead;
import com.maticcm.failguard.storage.DurabilityReceipt;
import com.maticcm.failguard.storage.MutationCodec;
import com.maticcm.failguard.storage.TickMutation;
import com.maticcm.failguard.storage.content.ContentCatalog;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class PaperRecoveryCustodyTest {
    @Test
    void checksEarlierMembersEvenWhenThePinnedHeadIsIntact(@TempDir Path directory) throws Exception {
        UUID stream = UUID.randomUUID();
        var first = new TickMutation(stream, UUID.randomUUID(), 1, 1, 0, new byte[] {1});
        var latest = new TickMutation(stream, UUID.randomUUID(), 1, 2, 1, new byte[] {2});
        var head = new CommittedHead(stream, latest.operation(), 1, 2, DurabilityReceipt.digestOf(latest));
        String deployment = HexFormat.of().formatHex(MutationCodec.blake3(new byte[] {3}));
        try (var catalog = ContentCatalog.open(directory, 10, 1024, 4096);
             var custody = PaperRecoveryCustody.retain(catalog, head, deployment, List.of(first, latest))) {
            assertEquals(latest, custody.verifyAndReadHead());
            byte[] corrupt = MutationCodec.encode(first);
            corrupt[corrupt.length - 1] ^= 1;
            Path earlierMember = directory.resolve("blobs").resolve(HexFormat.of().formatHex(DurabilityReceipt.digestOf(first)));
            Files.write(earlierMember, corrupt);
            assertThrows(IOException.class, custody::verifyAndReadHead);
        }
    }
}
