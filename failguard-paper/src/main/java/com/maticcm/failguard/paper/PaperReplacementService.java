package com.maticcm.failguard.paper;

import com.maticcm.failguard.database.CommitStore;
import com.maticcm.failguard.database.OwnershipStore;
import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.database.ProxyBootStore;
import com.maticcm.failguard.database.RouteClosureStore;
import com.maticcm.failguard.database.RouteSuccessorStore;
import com.maticcm.failguard.storage.TickJournal;
import com.maticcm.failguard.storage.TickMutation;
import java.io.IOException;
import java.security.PublicKey;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.bukkit.Bukkit;

/** Observes signed route closure and takes replacement ownership before reconciling the journal. */
public final class PaperReplacementService {
    private final DataSource database;
    private final UUID stream;
    private final UUID originalProxy;
    private final PublicKey proxyKey;
    private final ProxyBootStore boots;
    private final RouteClosureStore originalClosure;
    private final OwnershipStore ownership;
    private final CommitStore commits;

    PaperReplacementService(DataSource database, UUID stream, UUID originalProxy, PublicKey proxyKey,
                            PublicKey standbyKey) {
        this.database = database;
        this.stream = stream;
        this.originalProxy = originalProxy;
        this.proxyKey = proxyKey;
        boots = new ProxyBootStore(database, proxyKey);
        originalClosure = new RouteClosureStore(database, originalProxy, proxyKey);
        ownership = new OwnershipStore(database);
        commits = new CommitStore(database, standbyKey);
    }

    public Optional<ClosedRoute> observe(long departingEpoch) throws SQLException {
        requireWorker();
        var boot = boots.current(stream).orElse(null);
        if (boot == null || boot.generation() > 3) {
            return Optional.empty();
        }
        var first = boot.generation() == 1 ? boot : boots.generation(stream, 1).orElse(null);
        if (first == null || !first.session().equals(originalProxy)) {
            return Optional.empty();
        }
        if (originalClosure.isClosed(stream, departingEpoch)) {
            return observed(boot, departingEpoch,
                    (session, ttl) -> originalClosure.tryAcquireAfterClose(stream, session, departingEpoch, ttl));
        }
        if (boot.generation() == 2 && boot.predecessor().equals(originalProxy)) {
            var direct = new RouteSuccessorStore(database, originalProxy, boot.session(), proxyKey);
            var unreleased = RouteSuccessorStore.afterUnreleasedCommit(database, originalProxy, boot.session(), proxyKey);
            for (var closure : List.of(direct, unreleased)) {
                if (closure.isClosed(stream, departingEpoch)) {
                    return observed(boot, departingEpoch,
                            (session, ttl) -> closure.tryAcquireAfterClose(stream, session, departingEpoch, ttl));
                }
            }
        }
        if (boot.generation() == 3) {
            return observeThirdBoot(boot, departingEpoch);
        }
        return Optional.empty();
    }

    private Optional<ClosedRoute> observeThirdBoot(ProxyBootStore.Proof boot, long departingEpoch)
            throws SQLException {
        var middle = boots.generation(stream, 2).orElse(null);
        if (middle == null || !middle.predecessor().equals(originalProxy)
                || !boot.predecessor().equals(middle.session())) {
            return Optional.empty();
        }
        var prior = new RouteSuccessorStore(database, originalProxy, middle.session(), proxyKey);
        if (prior.isClosedOnFollowingBoot(stream, departingEpoch, boot.session())) {
            return observed(boot, departingEpoch, (session, ttl) ->
                    prior.tryAcquireOnFollowingBoot(stream, session, departingEpoch, ttl, boot.session()));
        }
        var interrupted = RouteSuccessorStore.afterInterruptedSuccession(database, originalProxy, boot.session(), proxyKey);
        if (interrupted.isClosed(stream, departingEpoch)) {
            return observed(boot, departingEpoch,
                    (session, ttl) -> interrupted.tryAcquireAfterClose(stream, session, departingEpoch, ttl));
        }
        return Optional.empty();
    }

    private Optional<ClosedRoute> observed(ProxyBootStore.Proof boot, long departingEpoch, Acquisition acquisition) {
        return Optional.of(new ClosedRoute(boot.session(), (session, ttl) -> {
            try {
                return acquisition.tryAcquire(session, ttl);
            } catch (SQLException failure) {
                try {
                    var stored = ownership.current(stream).filter(owner -> owner.session().equals(session)
                            && owner.epoch() - 1 == departingEpoch);
                    if (stored.isPresent()) {
                        return stored;
                    }
                } catch (SQLException readback) {
                    failure.addSuppressed(readback);
                }
                throw failure;
            }
        }));
    }

    /** The caller has stopped accepting prepares before it reconciles the detached journal. */
    public List<TickMutation> reconcile(Fence replacement, TickJournal journal) throws IOException, SQLException {
        requireWorker();
        return commits.recover(replacement, journal);
    }

    @FunctionalInterface
    private interface Acquisition {
        Optional<Fence> tryAcquire(UUID session, Duration ttl) throws SQLException;
    }

    public static final class ClosedRoute {
        private final UUID servingProxy;
        private final Acquisition acquisition;

        private ClosedRoute(UUID servingProxy, Acquisition acquisition) {
            this.servingProxy = servingProxy;
            this.acquisition = acquisition;
        }

        public UUID servingProxy() {
            return servingProxy;
        }

        /** The SQL acquire rechecks the exact proof and previous owner under the stream lock. */
        public Optional<Fence> tryAcquire(UUID session, Duration ttl) throws SQLException {
            requireWorker();
            return acquisition.tryAcquire(session, ttl);
        }
    }

    private static void requireWorker() {
        if (Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("Replacement ownership requires an I/O worker");
        }
    }
}
