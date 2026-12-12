package com.maticcm.failguard.velocity;

import com.maticcm.failguard.database.OwnershipStore;
import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.database.RouteReleaseStore;
import com.maticcm.failguard.database.SqlFailures;
import com.maticcm.failguard.storage.CommittedHead;
import com.velocitypowered.api.scheduler.ScheduledTask;
import com.velocitypowered.api.scheduler.Scheduler;
import io.netty.channel.Channel;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import javax.sql.DataSource;
import org.slf4j.Logger;

/** Publishes signed permits independently of both the backend event loop and closure worker. */
public final class VelocityReleaseService implements AutoCloseable {
    private final OwnershipStore ownership;
    private final RouteReleaseStore permits;
    private final PrivateKey signingKey;
    private final VelocityRouteClosure closure;
    private final Logger logger;
    private final ScheduledTask worker;
    private final ReentrantLock advancing = new ReentrantLock();
    private volatile boolean stopped;
    private Fence authorizedOwner;
    private CommittedHead releasedHead;

    VelocityReleaseService(DataSource database, VelocityRouteClosure closure, PublicKey proxyKey, PrivateKey signingKey,
                           Scheduler scheduler, Object plugin, Logger logger) {
        this.closure = Objects.requireNonNull(closure);
        this.ownership = new OwnershipStore(database);
        this.permits = new RouteReleaseStore(database, closure.proxySession(), proxyKey);
        this.signingKey = Objects.requireNonNull(signingKey);
        this.logger = logger;
        worker = scheduler.buildTask(plugin, this::advance).delay(Duration.ofMillis(200))
                .repeat(Duration.ofMillis(200)).schedule();
    }

    private void advance() {
        if (!advancing.tryLock()) {
            return;
        }
        try {
            var route = closure.releaseTarget();
            if (stopped || route == null) {
                return;
            }
            try {
                var owner = ownership.current(closure.stream()).orElse(null);
                if (owner == null || route.epoch() != owner.epoch()
                        || (authorizedOwner != null && !authorizedOwner.equals(owner))) {
                    return;
                }
                var grant = grant(route.frontend(), route.backend(), owner, Optional.ofNullable(releasedHead));
                if (grant.isPresent()) {
                    releasedHead = grant.orElseThrow();
                    authorizedOwner = owner;
                    logger.info("M6_PROXY_RELEASE_GRANTED sequence={}", releasedHead.tick());
                }
            } catch (SQLException failure) {
                if (!SqlFailures.connectionUnavailable(failure) && !(failure instanceof SQLTimeoutException)) {
                    withdraw(route, failure);
                }
            } catch (RuntimeException failure) {
                withdraw(route, failure);
            }
        } finally {
            advancing.unlock();
        }
    }

    private void withdraw(VelocityRouteClosure.ReleaseTarget route, Exception failure) {
        if (!stopped && route.equals(closure.releaseTarget())) {
            logger.warn("Protected release publisher failed ({})", failure.getClass().getSimpleName());
            closure.request(route.frontend(), route.epoch(), authorizedOwner);
        }
    }

    private Optional<CommittedHead> grant(Channel frontend, Channel backend, Fence owner,
                                          Optional<CommittedHead> previous) throws SQLException {
        if (frontend.eventLoop().inEventLoop() || backend.eventLoop().inEventLoop()) {
            throw new IllegalStateException("Release authorization requires an I/O worker");
        }
        if (stopped || frontend == backend || !frontend.isActive() || !backend.isActive()
                || !closure.canRelease(frontend, backend, owner)) {
            return Optional.empty();
        }
        var grant = permits.grantCurrentHead(owner, signingKey, previous);
        if (grant.isPresent()) {
            closure.recordAuthorizedOwner(frontend, backend, owner);
        }
        return grant;
    }

    @Override
    public void close() {
        stopped = true;
        worker.cancel();
        advancing.lock();
        advancing.unlock();
    }
}
