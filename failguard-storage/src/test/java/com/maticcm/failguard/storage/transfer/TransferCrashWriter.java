package com.maticcm.failguard.storage.transfer;

import com.maticcm.failguard.storage.MutationCodec;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CountDownLatch;

final class TransferCrashWriter {
    static final byte[] FIRST = {1, 2, 3};
    static final byte[] SECOND = {4, 5};
    static final byte[] COMPLETE = {1, 2, 3, 4, 5};

    public static void main(String[] args) throws Exception {
        try (var transfer = ChunkTransfer.open(Path.of(args[0]), plan(), 5)) {
            switch (args[1]) {
                case "chunk-before" -> transfer.accept(0, FIRST, TransferCrashWriter::barrier);
                case "chunk-after" -> {
                    transfer.accept(0, FIRST);
                    barrier();
                }
                case "artifact-before", "artifact-after" -> {
                    transfer.accept(0, FIRST);
                    transfer.accept(1, SECOND);
                    if (args[1].equals("artifact-before")) {
                        transfer.stageArtifact(TransferCrashWriter::barrier);
                    } else {
                        transfer.stageArtifact();
                        barrier();
                    }
                }
                default -> throw new IllegalArgumentException("Invalid crash boundary");
            }
        }
    }

    static ChunkTransfer.Plan plan() {
        return new ChunkTransfer.Plan(5, 3, digest(COMPLETE), List.of(digest(FIRST), digest(SECOND)));
    }

    static String digest(byte[] bytes) {
        return HexFormat.of().formatHex(MutationCodec.blake3(bytes));
    }

    private static void barrier() {
        System.out.println("BARRIER");
        System.out.flush();
        try {
            new CountDownLatch(1).await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
