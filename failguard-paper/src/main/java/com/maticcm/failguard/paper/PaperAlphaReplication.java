package com.maticcm.failguard.paper;

import com.maticcm.failguard.database.AlphaSettings;
import com.maticcm.failguard.database.OwnershipStore;
import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.database.ProxyBootStore;
import com.maticcm.failguard.storage.TickJournal;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.UUID;
import javax.sql.DataSource;

/** Owns initial experimental writer custody and the other backend's authenticated prepare receiver. */
final class PaperAlphaReplication implements AutoCloseable {
    private static final Duration LEASE = Duration.ofSeconds(10);
    private final FailGuardPaper plugin;
    private final AlphaSettings settings;
    private final DataSource database;
    private final OwnershipStore ownership;
    private final AlphaSettings.Peer peer;
    private final ProxyBootStore boots;
    private final AlphaSettings.Identity replicaIdentity;
    private volatile boolean stopped;

    PaperAlphaReplication(FailGuardPaper plugin, AlphaSettings settings, DataSource database) throws Exception {
        this.plugin = plugin;
        this.settings = settings;
        this.database = database;
        ownership = new OwnershipStore(database);
        peer = settings.peer();
        boots = new ProxyBootStore(database, settings.proxySignatures());
        replicaIdentity = settings.role().equals("standby") ? settings.signingIdentity() : null;
    }

    void start() {
        Thread.ofVirtual().name("failguard-alpha-replication").start(this::run);
    }

    private void run() {
        try {
            var boot = awaitInitialBoot();
            if (boot == null) {
                return;
            }
            if (settings.role().equals("primary")) {
                runInitialPrimary(boot);
            } else {
                runInitialReplica(boot);
            }
        } catch (InterruptedException stoppedWorker) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            plugin.getLogger().warning("FailGuard alpha replication startup refused ("
                    + failure.getClass().getSimpleName() + ")");
        }
    }

    private ProxyBootStore.Proof awaitInitialBoot() throws Exception {
        while (!stopped) {
            var boot = boots.current(settings.stream()).orElse(null);
            if (boot != null) {
                return boot.generation() == 1 ? boot : null;
            }
            Thread.sleep(250);
        }
        return null;
    }

    private void runInitialPrimary(ProxyBootStore.Proof boot) throws Exception {
        if (stopped || !isInitialBoot(boot)) {
            return;
        }
        var owner = ownership.tryAcquire(settings.stream(), UUID.randomUUID(), 0, LEASE).orElse(null);
        if (owner == null || stopped || !isInitialBoot(boot)) {
            return;
        }
        plugin.startProtectedSimulationHealth(database, owner);
        plugin.getLogger().info("FAILGUARD_ALPHA_WRITER_ACQUIRED epoch=" + owner.epoch());
        try {
            while (!stopped && isInitialBoot(boot) && ownership.renew(owner, LEASE)) {
                Thread.sleep(1000);
            }
        } finally {
            plugin.stopProtectedSimulationHealth();
        }
    }

    private void runInitialReplica(ProxyBootStore.Proof boot) throws Exception {
        Fence active = null;
        while (!stopped && isInitialBoot(boot) && active == null) {
            active = ownership.current(settings.stream()).orElse(null);
            if (active == null) {
                Thread.sleep(250);
            }
        }
        if (stopped || active == null || active.epoch() != 1 || !isInitialBoot(boot)) {
            return;
        }
        var journal = TickJournal.open(settings.directory().resolve("initial-replica.journal"),
                settings.stream(), TickJournal.DEFAULT_LIMIT);
        PaperReplicaReceiver receiver;
        try {
            journal.adoptEpoch(active.epoch());
            var expected = peer.expectedCertificate().getEncoded();
            receiver = PaperReplicaReceiver.start(peer.tls(), peer.endpoint(), database, active, journal,
                    replicaIdentity.privateKey(), replicaIdentity.publicKey(), (session, fence) -> {
                        if (!MessageDigest.isEqual(expected, session.getPeerCertificates()[0].getEncoded())) {
                            throw new GeneralSecurityException("Unexpected prepare peer certificate");
                        }
                        if (stopped || !isInitialBoot(boot) || ownership.current(fence.stream()).filter(fence::equals).isEmpty()) {
                            throw new IOException("Initial replica has no current active fence");
                        }
                    }, plugin.getLogger());
        } catch (Exception | Error failure) {
            try {
                journal.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
        try (receiver) {
            plugin.getLogger().info("FAILGUARD_ALPHA_REPLICA_RECEIVER_ACTIVE epoch=" + active.epoch());
            while (!stopped && isInitialBoot(boot) && ownership.current(active.stream()).filter(active::equals).isPresent()) {
                Thread.sleep(250);
            }
        }
    }

    private boolean isInitialBoot(ProxyBootStore.Proof boot) throws java.sql.SQLException {
        return boots.current(boot.stream()).filter(current -> current.generation() == boot.generation()
                && current.session().equals(boot.session())).isPresent();
    }

    @Override
    public void close() {
        stopped = true;
    }
}
