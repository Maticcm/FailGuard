package com.maticcm.failguard.paper;

import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.database.SimulationHealthStore;
import java.sql.SQLException;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.logging.Logger;
import javax.sql.DataSource;

/** Publishes a detached completed-tick counter under one exact, independently acquired fence. */
final class PaperSimulationHealth implements AutoCloseable {
    private final SimulationHealthStore health;
    private final Fence owner;
    private final LongSupplier completedTicks;
    private final Logger logger;
    private final ScheduledExecutorService worker;
    private long sequence;
    private boolean published;
    private boolean databaseUnavailable;

    PaperSimulationHealth(DataSource database, Fence owner, LongSupplier completedTicks, Logger logger) {
        this.health = new SimulationHealthStore(database);
        this.owner = Objects.requireNonNull(owner);
        this.completedTicks = completedTicks;
        this.logger = logger;
        this.worker = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("failguard-paper-health").factory());
        worker.scheduleWithFixedDelay(this::publish, 0, 200, TimeUnit.MILLISECONDS);
    }

    private void publish() {
        long tick = completedTicks.getAsLong();
        if (tick == 0) {
            return;
        }
        try {
            if (!health.publish(owner, ++sequence, tick)) {
                worker.shutdown();
                return;
            }
            if (!published) {
                published = true;
                logger.info("M6_PRIMARY_HEALTH_PUBLISHED");
            }
            databaseUnavailable = false;
        } catch (SQLException failure) {
            if (!databaseUnavailable) {
                databaseUnavailable = true;
                logger.info("M6_PRIMARY_DATABASE_UNAVAILABLE");
            }
        }
    }

    @Override
    public void close() {
        worker.shutdownNow();
    }
}
