package com.maticcm.failguard.paper;

import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.database.RouteReleaseStore;
import com.maticcm.failguard.storage.TickMutation;
import io.netty.channel.Channel;
import io.netty.util.concurrent.Future;
import java.security.PublicKey;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.bukkit.Bukkit;

/** Verifies the exact signed serving permit before scheduling a drain on the bound channel. */
public final class PaperReleaseService {
    private final RouteReleaseStore permits;
    private final Logger logger;

    PaperReleaseService(DataSource database, UUID proxySession, PublicKey proxyKey, Logger logger) {
        this.permits = new RouteReleaseStore(database, proxySession, proxyKey);
        this.logger = logger;
    }

    public boolean allows(Fence owner, TickMutation mutation, Channel channel) throws SQLException {
        requireWorker(channel);
        return permits.allows(owner, mutation);
    }

    public void awaitPermit(Fence owner, TickMutation mutation, Channel channel)
            throws SQLException, InterruptedException {
        requireWorker(channel);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (channel.isActive()) {
            if (permits.allows(owner, mutation)) {
                logger.info("M6_RELEASE_AUTHORIZED sequence=" + mutation.tick());
                return;
            }
            if (System.nanoTime() >= deadline) {
                break;
            }
            Thread.sleep(25);
        }
        throw new IllegalStateException("Signed proxy release permit unavailable");
    }

    /** A probe can add a wire-order witness immediately before the drain. */
    public Future<Integer> release(Fence owner, TickMutation mutation, EncodedOutputHold.Batch batch, IntSupplier prefixLength,
                                   Runnable beforeDrain) throws SQLException, InterruptedException {
        var hold = batch.hold;
        var channel = hold.channel();
        requireWorker(channel);
        if (batch.sequence != mutation.tick() || !hold.isCurrentBatch(batch)) {
            return channel.eventLoop().newFailedFuture(new IllegalStateException("Release batch is stale"));
        }
        awaitPermit(owner, mutation, channel);
        var result = channel.eventLoop().<Integer>newPromise();
        result.setUncancellable();
        channel.eventLoop().execute(() -> {
            if (!hold.isCurrentBatch(batch)) {
                result.setFailure(new IllegalStateException("Release batch is stale"));
                return;
            }
            try {
                if (!hold.isUsable() || !hold.isArmed() || hold.size() == 0) {
                    throw new IllegalStateException("Protected output hold is unavailable");
                }
                var flushed = channel.newPromise();
                int prefix = prefixLength.getAsInt();
                beforeDrain.run();
                int count = hold.drain(batch, prefix, flushed);
                flushed.addListener(outcome -> {
                    if (outcome.isSuccess()) {
                        result.setSuccess(count);
                    } else {
                        channel.close();
                        result.setFailure(outcome.cause());
                    }
                });
            } catch (RuntimeException failure) {
                channel.close();
                result.setFailure(failure);
            }
        });
        return result;
    }

    private static void requireWorker(Channel channel) {
        if (Bukkit.isPrimaryThread() || channel.eventLoop().inEventLoop()) {
            throw new IllegalStateException("Release authorization requires an I/O worker");
        }
    }
}
