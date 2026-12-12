package com.maticcm.failguard.velocity;

import com.maticcm.failguard.database.RouteReadinessStore;
import com.maticcm.failguard.database.RouteReadinessStore.Proof;
import com.velocitypowered.api.event.EventTask;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.scheduler.ScheduledTask;
import com.velocitypowered.api.scheduler.Scheduler;
import io.netty.channel.Channel;
import java.io.IOException;
import java.security.PublicKey;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import javax.sql.DataSource;
import net.kyori.adventure.text.Component;
import org.slf4j.Logger;

/** Serves the exact recovered checkpoint while the signed boot, owner and head remain current. */
public final class VelocityStandbyAdmission implements AutoCloseable {
    private record Request(Channel frontend, CompletableFuture<Boolean> allowed) {}
    private record Serving(Channel frontend, Proof proof) {}

    private final VelocityBootCustody custody;
    private final VelocityRouteClosure closure;
    private final RouteReadinessStore readiness;
    private final RegisteredServer standby;
    private final Logger logger;
    private final ScheduledTask worker;
    private final AtomicReference<Request> pending = new AtomicReference<>();
    private final ReentrantLock advancing = new ReentrantLock();
    private volatile boolean stopped;
    private volatile boolean invalidated;
    private boolean observedReady;
    private Serving serving;
    private Channel retiring;

    VelocityStandbyAdmission(DataSource source, VelocityBootCustody custody, VelocityRouteClosure closure,
                             RegisteredServer standby, PublicKey standbyKey, PublicKey proxyKey,
                             Scheduler scheduler, Object plugin, Logger logger) {
        this.custody = custody;
        this.closure = closure;
        this.standby = standby;
        this.logger = logger;
        readiness = new RouteReadinessStore(source, custody.proof().session(), standbyKey, proxyKey);
        worker = scheduler.buildTask(plugin, this::advance).delay(Duration.ofMillis(200))
                .repeat(Duration.ofMillis(200)).schedule();
    }

    public EventTask admit(ServerPreConnectEvent event, Channel frontend) {
        var result = new CompletableFuture<Boolean>();
        var decision = result.thenAccept(allowed -> {
            if (allowed && frontend.isActive() && eligibleBoot()) {
                event.setResult(ServerPreConnectEvent.ServerResult.allowed(standby));
            } else {
                event.setResult(ServerPreConnectEvent.ServerResult.denied());
                logger.info("M6_PROXY_READINESS_DENIED");
                event.getPlayer().disconnect(Component.text("Recovered checkpoint is not ready"));
            }
        });
        var request = new Request(frontend, result);
        if (!eligibleBoot() || !pending.compareAndSet(null, request)) {
            result.complete(false);
        } else if (!eligibleBoot() && pending.compareAndSet(request, null)) {
            result.complete(false);
        }
        return EventTask.resumeWhenComplete(decision);
    }

    private boolean eligibleBoot() {
        var publication = closure.publication();
        return !stopped && !invalidated && custody.isValid() && publication != VelocityRouteClosure.Publication.FAILED
                && (custody.proof().generation() > 1 || publication == VelocityRouteClosure.Publication.PUBLISHED);
    }

    private void advance() {
        if (!advancing.tryLock()) {
            return;
        }
        Request request = pending.get();
        try {
            refresh(request);
        } finally {
            if (request != null && pending.compareAndSet(request, null)) {
                request.allowed().complete(false);
            }
            advancing.unlock();
        }
    }

    private void refresh(Request request) {
        if (!eligibleBoot()) {
            closeServing();
            return;
        }
        try {
            if (serving != null && !serving.frontend().isActive()) {
                serving = null;
            }
            Proof proof;
            if (serving == null) {
                proof = readiness.current(custody.proof().stream()).orElse(null);
            } else {
                proof = readiness.isCurrent(serving.proof()) ? serving.proof() : null;
            }
            if (proof == null) {
                invalidateObservedReadiness();
                return;
            }
            if (!observedReady) {
                observedReady = true;
                logger.info("M6_PROXY_STANDBY_ROUTE");
            }
            if (request != null && eligibleBoot() && request.frontend().isActive()
                    && (serving == null || serving.frontend() == request.frontend())) {
                serving = new Serving(request.frontend(), proof);
                request.allowed().complete(true);
            }
        } catch (SQLException | RuntimeException failure) {
            invalidateObservedReadiness();
        }
    }

    private void invalidateObservedReadiness() {
        if (observedReady) {
            invalidated = true;
            logger.info("M6_PROXY_STANDBY_WITHDRAWN");
            closeServing();
        }
    }

    private void closeServing() {
        if (serving != null) {
            retiring = serving.frontend();
            retiring.close();
            serving = null;
        }
    }

    @Override
    public void close() throws IOException {
        stopped = true;
        worker.cancel();
        advancing.lock();
        try {
            closeServing();
            var request = pending.getAndSet(null);
            if (request != null) {
                request.allowed().complete(false);
            }
            if (retiring != null) {
                try {
                    if (!retiring.closeFuture().await(5, TimeUnit.SECONDS) || retiring.isOpen()) {
                        throw new IOException("Standby frontend did not close before boot custody release");
                    }
                } catch (InterruptedException stoppedWorker) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while closing the standby frontend", stoppedWorker);
                }
            }
        } finally {
            advancing.unlock();
        }
    }
}
