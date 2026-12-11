package com.maticcm.failguard.storage.reconcile;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

final class ReconciliationCrashWorker {
    public static void main(String[] args) throws Exception {
        try (var queue = DirtyReconciliation.open(Path.of(args[0]))) {
            queue.claim().orElseThrow();
            queue.request(DirtyReconciliation.Reason.WATCH_EVENT);
            System.out.println("BARRIER");
            System.out.flush();
            new CountDownLatch(1).await();
        }
    }
}
