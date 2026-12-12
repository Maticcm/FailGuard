package com.maticcm.failguard.velocity;

import com.maticcm.failguard.database.OwnershipStore;
import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.database.RouteClosureStore;
import com.maticcm.failguard.database.SqlFailures;
import com.velocitypowered.api.scheduler.ScheduledTask;
import com.velocitypowered.api.scheduler.Scheduler;
import io.netty.channel.Channel;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import javax.sql.DataSource;
import org.slf4j.Logger;

/** Withdraws one protected route and publishes its closure while the proxy holds boot custody. */
public final class VelocityRouteClosure implements AutoCloseable {
    public enum Publication { IDLE, CLOSING, PUBLISHED, FAILED }

    private record Request(Channel frontend, long epoch, Fence knownOwner) {}

    private final RouteClosureStore closures;
    private final OwnershipStore ownership;
    private final VelocityBootCustody custody;
    private final PrivateKey key;
    private final Logger logger;
    private final ScheduledTask worker;
    private final AtomicReference<Request> requested = new AtomicReference<>();
    private final ReentrantLock advancing = new ReentrantLock();
    private volatile Publication terminal;
    private volatile boolean stopped;
    private RouteClosureStore.Proof pending;

    VelocityRouteClosure(DataSource source, VelocityBootCustody custody, PublicKey verificationKey, PrivateKey key,
                         Scheduler scheduler, Object plugin, Logger logger) {
        this.custody = Objects.requireNonNull(custody);
        this.closures = new RouteClosureStore(source, custody.proof().session(), verificationKey);
        this.ownership = new OwnershipStore(source);
        this.key = Objects.requireNonNull(key);
        this.logger = logger;
        worker = scheduler.buildTask(plugin, this::advance).delay(Duration.ofMillis(100))
                .repeat(Duration.ofMillis(100)).schedule();
    }

    /** Closes the serving gate immediately. The owning plugin's worker closes and signs the route. */
    public void request(Channel frontend, long epoch, Fence knownOwner) {
        Objects.requireNonNull(frontend);
        if (epoch <= 0 || (knownOwner != null && (!stream().equals(knownOwner.stream()) || epoch != knownOwner.epoch()))) {
            throw new IllegalArgumentException("Invalid route closure scope");
        }
        var previous = requested.compareAndExchange(null, new Request(frontend, epoch, knownOwner));
        if (previous == null) {
            frontend.close();
        } else if (previous.frontend() != frontend || previous.epoch() != epoch) {
            throw new IllegalStateException("A different protected route is already withdrawing");
        }
    }

    public Publication publication() {
        var result = terminal;
        return result != null ? result : requested.get() == null ? Publication.IDLE : Publication.CLOSING;
    }

    boolean canRelease(Fence owner) {
        return !stopped && requested.get() == null && custody.isValid() && stream().equals(owner.stream());
    }

    UUID proxySession() {
        return custody.proof().session();
    }

    private UUID stream() {
        return custody.proof().stream();
    }

    private void advance() {
        if (!advancing.tryLock()) {
            return;
        }
        try {
            publishRequestedClosure();
        } finally {
            advancing.unlock();
        }
    }

    private void publishRequestedClosure() {
        var request = requested.get();
        if (stopped || terminal != null || request == null) {
            return;
        }
        try {
            if (pending == null) {
                var socket = request.frontend().closeFuture();
                if (!socket.await(5, TimeUnit.SECONDS) || !socket.isSuccess() || request.frontend().isOpen()) {
                    throw new IllegalStateException("Could not close the old client socket");
                }
                var owner = request.knownOwner() == null ? ownership.recordedOwner(stream()).orElseThrow()
                        : request.knownOwner();
                if (owner.epoch() != request.epoch()) {
                    throw new IllegalStateException("The closed frontend does not match the recorded owner");
                }
                pending = RouteClosureStore.sign(owner, proxySession(), key);
            }
            if (!custody.isValid()) {
                throw new IllegalStateException("The proxy lost boot custody before closure publication");
            }
            if (!closures.hasPublished(pending)) {
                closures.publish(pending);
            }
            terminal = Publication.PUBLISHED;
            logger.info("M6_PROXY_ROUTE_REVOKED");
        } catch (SQLException failure) {
            if (!SqlFailures.connectionUnavailable(failure) && !(failure instanceof SQLTimeoutException)) {
                fail(failure);
            }
        } catch (InterruptedException stoppedWorker) {
            Thread.currentThread().interrupt();
            fail(stoppedWorker);
        } catch (GeneralSecurityException | RuntimeException failure) {
            fail(failure);
        }
    }

    private void fail(Exception failure) {
        logger.error("Protected route closure failed ({})", failure.getClass().getSimpleName());
        terminal = Publication.FAILED;
    }

    @Override
    public void close() {
        stopped = true;
        worker.cancel();
        // Wait for the worker before the caller relinquishes the boot lock.
        advancing.lock();
        advancing.unlock();
    }
}
