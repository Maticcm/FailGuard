package com.maticcm.failguard.paper;

import com.maticcm.failguard.database.AlphaSettings;
import com.maticcm.failguard.database.CommitStore;
import com.maticcm.failguard.database.OwnershipStore;
import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.database.ProxyBootStore;
import com.maticcm.failguard.storage.TickJournal;
import com.maticcm.failguard.storage.TickMutation;
import com.maticcm.failguard.storage.content.ContentCatalog;
import com.maticcm.failguard.storage.sync.DeploymentManifest;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.UUID;
import javax.sql.DataSource;
import javax.net.ssl.SSLSocket;
import org.bukkit.Bukkit;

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
    private final DeploymentManifest deployment;
    private record Serving(ProxyBootStore.Proof boot, Fence owner, PaperAlphaGameplay gameplay,
                           PaperRecoveryService.Admission recovered) {}
    private volatile Serving serving;
    private volatile boolean stopped;

    PaperAlphaReplication(FailGuardPaper plugin, AlphaSettings settings, DataSource database) throws Exception {
        this.plugin = plugin;
        this.settings = settings;
        this.database = database;
        ownership = new OwnershipStore(database);
        peer = settings.peer();
        boots = new ProxyBootStore(database, settings.proxySignatures());
        replicaIdentity = settings.role().equals("standby") ? settings.signingIdentity() : null;
        deployment = settings.hasGameplay() ? PaperAlphaDeployment.verify(plugin, settings) : null;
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
                if (deployment != null && serving == null && authenticatedReceiver()) {
                    if (!hasModernForwarding()) {
                        throw new IOException("Alpha gameplay requires Velocity modern forwarding");
                    }
                    var key = settings.replicaSignatures();
                    var head = new CommitStore(database, key).head(owner.stream());
                    if (head != 0) {
                        throw new IOException("Initial alpha admission requires the initial empty commit chain");
                    }
                    var gameplay = new PaperAlphaGameplay(plugin, settings.chest(), owner, head,
                            plugin.protectedCommitService(database, peer.tls(), peer.endpoint(), key),
                            plugin.protectedReleaseService(database, boot.session(), settings.proxySignatures()));
                    publishServing(new Serving(boot, owner, gameplay, null), true);
                }
                Thread.sleep(1000);
            }
        } finally {
            closeServing();
            plugin.stopProtectedSimulationHealth();
        }
    }

    private boolean authenticatedReceiver() {
        try (var socket = (SSLSocket) peer.tls().getSocketFactory().createSocket()) {
            socket.connect(peer.endpoint(), 1000);
            socket.setSoTimeout(1000);
            var parameters = socket.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(parameters);
            socket.startHandshake();
            return MessageDigest.isEqual(peer.expectedCertificate().getEncoded(),
                    socket.getSession().getPeerCertificates()[0].getEncoded());
        } catch (IOException | GeneralSecurityException unavailable) {
            return false;
        }
    }

    private boolean hasModernForwarding() throws Exception {
        var loader = plugin.getServer().getClass().getClassLoader();
        var config = PaperCheckpointCapture.resolve(loader, "io.papermc.paper.configuration.GlobalConfiguration");
        var proxies = PaperCheckpointCapture.resolve(loader, config.getName() + "$Proxies");
        var velocity = PaperCheckpointCapture.resolve(loader, proxies.getName() + "$Velocity");
        var configuration = PaperCheckpointCapture.method(config, "get", config).invoke(null);
        var proxySettings = PaperCheckpointCapture.field(config, "proxies", proxies).get(configuration);
        var mode = PaperCheckpointCapture.field(proxies, "velocity", velocity).get(proxySettings);
        return PaperCheckpointCapture.field(velocity, "enabled", boolean.class).getBoolean(mode);
    }

    boolean canAdmit(UUID player) {
        var current = serving;
        if (Bukkit.isPrimaryThread() || stopped || current == null || !settings.player().equals(player)) {
            return false;
        }
        try {
            return isInitialBoot(current.boot()) && ownership.current(settings.stream()).filter(current.owner()::equals)
                    .isPresent() && (current.recovered() == null || current.recovered().allows(player))
                    && !stopped && serving == current;
        } catch (java.sql.SQLException | IOException unavailable) {
            return false;
        }
    }

    PaperAlphaGameplay gameplay() {
        var current = serving;
        return current == null ? null : current.gameplay();
    }

    private synchronized void publishServing(Serving next, boolean writable) {
        if (stopped) {
            next.gameplay().close();
            return;
        }
        serving = next;
        plugin.getLogger().info("FAILGUARD_ALPHA_GAMEPLAY_ADMISSION epoch=" + next.owner().epoch()
                + " writable=" + writable);
    }

    private synchronized void closeServing() {
        var current = serving;
        serving = null;
        if (current != null) {
            current.gameplay().close();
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
            if (deployment != null) {
                awaitReplacement(boot, active, receiver);
                return;
            }
            var admitted = active;
            while (!stopped && isInitialBoot(boot) && ownership.current(active.stream()).filter(admitted::equals).isPresent()) {
                Thread.sleep(250);
            }
        }
    }

    private void awaitReplacement(ProxyBootStore.Proof boot, Fence active, PaperReplicaReceiver receiver) throws Exception {
        var key = replicaIdentity.publicKey();
        var proxyKey = settings.proxySignatures();
        var replacement = plugin.protectedReplacementService(database, active.stream(), boot.session(), proxyKey, key);
        var session = UUID.randomUUID();
        while (!stopped && isInitialBoot(boot)) {
            var closure = replacement.observe(active.epoch()).orElse(null);
            if (closure != null && closure.servingProxy().equals(boot.session())) {
                var owner = closure.tryAcquire(session, LEASE).orElse(null);
                if (owner != null) {
                    try (var journal = receiver.stopAndTakeJournal()) {
                        recover(boot, owner, replacement, journal);
                    }
                    return;
                }
            }
            Thread.sleep(250);
        }
    }

    private void recover(ProxyBootStore.Proof boot, Fence owner, PaperReplacementService replacement, TickJournal journal)
            throws Exception {
        var lineage = replacement.reconcile(owner, journal);
        if (lineage.isEmpty() || stopped || !hasModernForwarding()) {
            return;
        }
        var chest = settings.chest();
        var world = PaperAlphaDeployment.recoveryWorld(plugin, chest.world());
        var root = settings.directory().resolve("recovery-catalog");
        if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(root);
        }
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !root.equals(root.toRealPath())) {
            throw new IOException("Alpha recovery catalog must be a canonical private directory");
        }
        var recovery = plugin.protectedRecoveryService(database, replicaIdentity.publicKey(),
                settings.proxySignatures(), replicaIdentity.privateKey());
        try (var catalog = ContentCatalog.open(root, 4096, TickMutation.MAX_PAYLOAD_BYTES + 64, TickJournal.DEFAULT_LIMIT);
             var staged = recovery.stage(owner, lineage, deployment.id(), catalog, world.root(), world.world(),
                     settings.player(), chest)) {
            var readiness = staged.verifyAndPublish(boot.session());
            var gameplay = new PaperAlphaGameplay(plugin, chest, owner, lineage.getLast().tick(), null, null);
            publishServing(new Serving(boot, owner, gameplay, readiness), false);
            try {
                while (!stopped && isInitialBoot(boot) && ownership.renew(owner, LEASE)) {
                    Thread.sleep(1000);
                }
            } finally {
                closeServing();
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
        closeServing();
    }
}
