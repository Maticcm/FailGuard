package com.maticcm.failguard.velocity;

import com.maticcm.failguard.database.OwnershipStore;
import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.database.RouteClosureStore;
import com.maticcm.failguard.database.RouteSuccessorStore;
import com.maticcm.failguard.database.SimulationHealthStore;
import com.maticcm.failguard.database.SqlFailures;
import com.velocitypowered.api.scheduler.ScheduledTask;
import com.velocitypowered.api.scheduler.Scheduler;
import io.netty.channel.Channel;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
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
    record ReleaseTarget(Channel frontend, Channel backend, long epoch) {}
    private record Route(Channel frontend, Channel backend, long epoch, VelocityBackendHeartbeat heartbeat,
                         boolean simulation, boolean authority, Fence owner) {}

    private static final Duration FRESH_PROCESS_AGE = Duration.ofSeconds(1);
    private static final Duration STALL_AGE = Duration.ofSeconds(2);

    private final RouteClosureStore closures;
    private final DataSource source;
    private final PublicKey verificationKey;
    private final OwnershipStore ownership;
    private final SimulationHealthStore health;
    private final VelocityBootCustody custody;
    private final PrivateKey key;
    private final Logger logger;
    private final ScheduledTask worker;
    private final AtomicReference<Request> requested = new AtomicReference<>();
    private final AtomicReference<Route> route = new AtomicReference<>();
    private final ReentrantLock advancing = new ReentrantLock();
    private volatile Publication terminal;
    private volatile boolean stopped;
    private boolean successorResolved;
    private RouteClosureStore.Proof pending;

    VelocityRouteClosure(DataSource source, VelocityBootCustody custody, PublicKey verificationKey, PrivateKey key,
                         Scheduler scheduler, Object plugin, Logger logger) {
        this.custody = Objects.requireNonNull(custody);
        this.source = source;
        this.verificationKey = verificationKey;
        this.closures = new RouteClosureStore(source, custody.proof().session(), verificationKey);
        this.ownership = new OwnershipStore(source);
        this.health = new SimulationHealthStore(source);
        this.key = Objects.requireNonNull(key);
        this.logger = logger;
        worker = scheduler.buildTask(plugin, this::advance).delay(Duration.ofMillis(100))
                .repeat(Duration.ofMillis(100)).schedule();
    }

    void supervise(Channel frontend, Channel backend, long epoch, VelocityBackendHeartbeat heartbeat,
                   boolean simulation, boolean authority) {
        var binding = new Route(frontend, backend, epoch, heartbeat, simulation, authority, null);
        route.updateAndGet(current -> {
            if (current != null && current.frontend().isActive() && current.frontend() != frontend) {
                throw new IllegalStateException("A different protected frontend is still active");
            }
            return binding;
        });
    }

    void recordAuthorizedOwner(Channel frontend, Channel backend, Fence owner) {
        route.updateAndGet(current -> current != null && current.frontend() == frontend
                && current.backend() == backend && current.epoch() == owner.epoch()
                ? new Route(frontend, backend, current.epoch(), current.heartbeat(), current.simulation(),
                            current.authority(), owner) : current);
    }

    /** Closes the serving gate immediately. The owning plugin's worker closes and signs the route. */
    public void request(Channel frontend, long epoch, Fence knownOwner) {
        Objects.requireNonNull(frontend);
        if (epoch <= 0 || (knownOwner != null && (!stream().equals(knownOwner.stream()) || epoch != knownOwner.epoch()))) {
            throw new IllegalArgumentException("Invalid route closure scope");
        }
        var binding = route.get();
        Fence withdrawingOwner = knownOwner;
        if (withdrawingOwner == null && binding != null && binding.frontend() == frontend && binding.epoch() == epoch) {
            withdrawingOwner = binding.owner();
        }
        var previous = requested.compareAndExchange(null, new Request(frontend, epoch, withdrawingOwner));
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

    boolean canRelease(Channel frontend, Channel backend, Fence owner) {
        var binding = route.get();
        return !stopped && terminal == null && requested.get() == null && custody.isValid()
                && stream().equals(owner.stream()) && binding != null && binding.frontend() == frontend
                && binding.backend() == backend && binding.epoch() == owner.epoch()
                && (binding.heartbeat() == null || binding.heartbeat().current())
                && (binding.owner() == null || binding.owner().equals(owner));
    }

    ReleaseTarget releaseTarget() {
        var binding = route.get();
        if (stopped || terminal != null || requested.get() != null || !custody.isValid()
                || custody.proof().generation() != 1 || binding == null || binding.epoch() != 1
                || !binding.frontend().isActive() || !binding.backend().isActive()) {
            return null;
        }
        return new ReleaseTarget(binding.frontend(), binding.backend(), binding.epoch());
    }

    UUID proxySession() {
        return custody.proof().session();
    }

    UUID stream() {
        return custody.proof().stream();
    }

    private void advance() {
        if (!advancing.tryLock()) {
            return;
        }
        try {
            if (!stopped && terminal == null && requested.get() == null) {
                var binding = route.get();
                if (binding != null && binding.frontend().isActive() && binding.backend().isActive()) {
                    superviseBoundRoute(binding);
                }
                recoverPredecessorClosure();
            }
            publishRequestedClosure();
        } finally {
            advancing.unlock();
        }
    }

    private void recoverPredecessorClosure() {
        var boot = custody.proof();
        if (successorResolved || boot.generation() < 2 || boot.generation() > 3 || !custody.isValid()) {
            return;
        }
        try {
            var oldOwner = ownership.recordedOwner(boot.stream()).orElse(null);
            if (oldOwner == null || oldOwner.epoch() != 1) {
                successorResolved = true;
                return;
            }
            var recovery = RouteSuccessorStore.recover(source, oldOwner, boot.session(), verificationKey, key);
            if (recovery != RouteSuccessorStore.Recovery.PENDING) {
                successorResolved = true;
                logger.info("M6_PROXY_SUCCESSOR_ROUTE_CLOSED result={}", recovery);
            }
        } catch (SQLException failure) {
            if (!SqlFailures.connectionUnavailable(failure) && !(failure instanceof SQLTimeoutException)) {
                fail(failure);
            }
        } catch (RuntimeException failure) {
            fail(failure);
        }
    }

    private void superviseBoundRoute(Route binding) {
        try {
            if (!custody.isValid()) {
                throw new IllegalStateException("Protected proxy lost local boot custody");
            }
            String reason = failureSignal(binding);
            if (reason != null && route.get() == binding && requested.get() == null) {
                logger.info(reason);
                request(binding.frontend(), binding.epoch(), binding.owner());
            }
        } catch (SQLException failure) {
            if (route.get() != binding || requested.get() != null) {
                return;
            }
            if (SqlFailures.connectionUnavailable(failure)) {
                logger.info("M6_PROXY_DATABASE_AUTHORITY_UNAVAILABLE");
                request(binding.frontend(), binding.epoch(), binding.owner());
            } else {
                fail(failure);
                binding.frontend().close();
            }
        } catch (RuntimeException failure) {
            fail(failure);
            binding.frontend().close();
        }
    }

    private String failureSignal(Route binding) throws SQLException {
        if (binding.heartbeat() != null && binding.heartbeat().timedOut()) {
            return "M6_PROXY_PRIMARY_LINK_TIMED_OUT";
        }
        var owner = binding.owner();
        if (owner == null) {
            return null;
        }
        if (binding.simulation()) {
            // This read does not lock the ownership row held by a suspended backend.
            var observation = health.observe(owner).orElse(null);
            if (observation != null) {
                if (observation.processAge().isNegative() || observation.simulationAge().isNegative()) {
                    throw new SQLException("Database time precedes the active health observation");
                }
                if (observation.simulationAge().compareTo(STALL_AGE) >= 0) {
                    if (observation.processAge().compareTo(STALL_AGE) >= 0) {
                        return "M6_PROXY_PRIMARY_PROCESS_STALLED";
                    }
                    if (observation.processAge().compareTo(FRESH_PROCESS_AGE) <= 0) {
                        return "M6_PROXY_PRIMARY_SIMULATION_STALLED";
                    }
                }
            }
        }
        return binding.authority() && ownership.current(stream()).filter(owner::equals).isEmpty()
                ? "M6_PROXY_PRIMARY_AUTHORITY_LOST" : null;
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
