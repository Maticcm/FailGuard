package com.maticcm.failguard.velocity;

import com.google.inject.Inject;
import com.maticcm.failguard.common.diagnostics.FetchDisplay;
import com.maticcm.failguard.common.diagnostics.LocalStatus;
import com.maticcm.failguard.database.AlphaSettings;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.EventTask;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import net.kyori.adventure.text.Component;
import org.slf4j.Logger;

@Plugin(id = "failguard", name = "FailGuard", version = "0.1.0-SNAPSHOT")
public final class FailGuardVelocity {
    private static final String VELOCITY_4_3_1_BUILD_45 =
            "0844bcabdcdb4f5b875906fd4c3365bc1bb76918e42bc595ed88ad195258dd75";
    private static final long VELOCITY_BYTES = 42_342_611;

    public static final class UnsupportedRuntime extends IOException {
        private UnsupportedRuntime(String message) {
            super(message);
        }
    }
    private final ProxyServer proxy;
    private final Logger logger;
    private final Path directory;
    private final AtomicBoolean rejectedClientHeartbeat = new AtomicBoolean();
    private volatile boolean runtimeQualified;
    private volatile boolean alphaConfigured;
    private VelocityBootCustody alphaCustody;
    private VelocityRouteClosure alphaClosure;
    private VelocityReleaseService alphaRelease;
    private VelocityStandbyAdmission alphaStandby;
    private volatile VelocityProtectedAdmission alphaAdmission;
    private boolean stopping;
    private long startedNanos;
    private String version;

    @Inject
    public FailGuardVelocity(ProxyServer proxy, Logger logger, @DataDirectory Path directory) {
        this.proxy = proxy;
        this.logger = logger;
        this.directory = directory;
    }

    @Subscribe
    public void onProxyInitialize(ProxyInitializeEvent event) {
        startedNanos = System.nanoTime();
        version = proxy.getPluginManager().fromInstance(this).orElseThrow().getDescription().getVersion().orElseThrow();
        var manager = proxy.getCommandManager();
        manager.register(manager.metaBuilder("failguard").aliases("fg").plugin(this).build(),
                new VelocityFetchCommand(this, proxy));
        showBootBanner();
        logger.info("FailGuard Velocity loaded. Cluster routing is unavailable in this build.");
        alphaConfigured = !Files.notExists(directory.resolve(AlphaSettings.FILE), LinkOption.NOFOLLOW_LINKS);
        if (alphaConfigured) {
            proxy.getScheduler().buildTask(this, this::initializeAlpha).schedule();
        }
    }

    private void initializeAlpha() {
        try {
            var settings = AlphaSettings.load(directory).orElseThrow();
            if (!settings.role().equals("proxy")) {
                throw new IOException("Expected the proxy role");
            }
            qualifyPinnedVelocity();
            var primary = proxy.getServer(settings.required("primary")).orElseThrow();
            var standby = proxy.getServer(settings.required("standby")).orElseThrow();
            if (primary.equals(standby)) {
                throw new IOException("Alpha requires distinct backends");
            }
            var database = settings.openDatabase();
            var identity = settings.signingIdentity();
            var custody = claimProtectedBoot(database, settings.directory(), settings.stream(), UUID.randomUUID(),
                    identity.publicKey(), identity.privateKey()).orElseThrow();
            synchronized (this) {
                if (stopping) {
                    custody.closeAfterFrontend(null);
                    return;
                }
                alphaCustody = custody;
                if (Files.isRegularFile(directory.resolve("replica-signing.pem"), LinkOption.NOFOLLOW_LINKS)) {
                    if (!hasModernForwarding()) {
                        throw new IOException("Alpha gameplay requires Velocity modern forwarding");
                    }
                    var replica = settings.replicaSignatures();
                    alphaClosure = protectedRouteClosure(database, custody, identity.publicKey(), identity.privateKey());
                    alphaStandby = protectedStandbyAdmission(database, custody, alphaClosure, standby, replica,
                            identity.publicKey());
                    alphaRelease = protectedReleaseService(database, alphaClosure, identity.publicKey(), identity.privateKey());
                    alphaAdmission = new VelocityProtectedAdmission(this, database, custody, alphaClosure, alphaStandby,
                            primary, settings.player(), true, false, true, true, logger, proxy.getClass().getClassLoader());
                    logger.info("FAILGUARD_ALPHA_PROXY_ADMISSION generation={}", custody.proof().generation());
                }
            }
            logger.info("FAILGUARD_ALPHA_BOOT_AUTHENTICATED generation={}", custody.proof().generation());
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            logger.warn("FailGuard alpha proxy initialization refused ({})", failure.getClass().getSimpleName());
        }
    }

    @Subscribe
    public EventTask gateConfiguredAlpha(ServerPreConnectEvent event) {
        if (alphaConfigured) {
            var admission = alphaAdmission;
            if (admission != null) {
                return admission.preConnect(event);
            }
            event.setResult(ServerPreConnectEvent.ServerResult.denied());
            event.getPlayer().disconnect(Component.text("FailGuard experimental cluster is not ready"));
        }
        return null;
    }

    @Subscribe
    public void bindConfiguredAlpha(ServerPostConnectEvent event) {
        var admission = alphaAdmission;
        if (admission != null) {
            admission.postConnect(event);
        }
    }

    private boolean hasModernForwarding() throws ReflectiveOperationException {
        var loader = proxy.getClass().getClassLoader();
        var configuration = Class.forName("com.velocitypowered.proxy.config.VelocityConfiguration", false, loader);
        var method = configuration.getMethod("getPlayerInfoForwardingMode");
        var value = method.invoke(configuration.cast(proxy.getConfiguration()));
        return value instanceof Enum<?> mode && mode.name().equals("MODERN");
    }

    @Subscribe
    public synchronized void shutdownAlpha(ProxyShutdownEvent event) {
        stopping = true;
        if (alphaCustody != null) {
            var admission = alphaAdmission;
            alphaAdmission = null;
            var frontend = admission == null ? null : admission.stopAdmission();
            if (alphaRelease != null) {
                alphaRelease.close();
            }
            if (alphaClosure != null) {
                alphaClosure.close();
            }
            try {
                if (alphaStandby != null) {
                    alphaStandby.close();
                }
                alphaCustody.closeAfterFrontend(frontend);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (IOException failure) {
                logger.warn("Could not release experimental proxy custody");
            }
        }
    }

    public VelocityReleaseService protectedReleaseService(DataSource database, VelocityRouteClosure closure,
                                                           PublicKey proxyKey, PrivateKey signingKey) {
        requirePinnedVelocity();
        return new VelocityReleaseService(database, closure, proxyKey, signingKey, proxy.getScheduler(), this, logger);
    }

    public VelocityRouteClosure protectedRouteClosure(DataSource database, VelocityBootCustody custody,
                                                       PublicKey proxyKey, PrivateKey signingKey) {
        requirePinnedVelocity();
        return new VelocityRouteClosure(database, custody, proxyKey, signingKey, proxy.getScheduler(), this, logger);
    }

    public VelocityStandbyAdmission protectedStandbyAdmission(DataSource database, VelocityBootCustody custody,
                                                               VelocityRouteClosure closure, RegisteredServer standby,
                                                               PublicKey standbyKey, PublicKey proxyKey) {
        requirePinnedVelocity();
        return new VelocityStandbyAdmission(database, custody, closure, standby, standbyKey, proxyKey,
                proxy.getScheduler(), this, logger);
    }

    public VelocityProtectedAdmission installProtectedAdmission(DataSource database, VelocityBootCustody custody,
                                                                 VelocityRouteClosure closure, VelocityStandbyAdmission standby,
                                                                 RegisteredServer primary, UUID playerId,
                                                                 boolean link, boolean simulation, boolean authority)
            throws ReflectiveOperationException, SQLException {
        requirePinnedVelocity();
        var admission = new VelocityProtectedAdmission(this, database, custody, closure, standby, primary, playerId,
                false, link, simulation, authority, logger, proxy.getClass().getClassLoader());
        proxy.getEventManager().register(this, admission);
        return admission;
    }

    public Optional<VelocityBootCustody> claimProtectedBoot(DataSource database, Path directory, UUID stream,
                                                            UUID proxySession, PublicKey proxyKey, PrivateKey key)
            throws IOException, SQLException {
        qualifyPinnedVelocity();
        proxy.getChannelRegistrar().register(MinecraftChannelIdentifier.from(VelocityBackendHeartbeat.CHANNEL));
        return VelocityBootCustody.claim(database, directory, stream, proxySession, proxyKey, key);
    }

    @Subscribe
    public void reserveProtectedHeartbeat(PluginMessageEvent event) {
        if (runtimeQualified && VelocityBackendHeartbeat.CHANNEL.equals(event.getIdentifier().getId())) {
            event.setResult(PluginMessageEvent.ForwardResult.handled());
            if (event.getSource() instanceof Player && rejectedClientHeartbeat.compareAndSet(false, true)) {
                logger.info("M6_PROXY_CLIENT_HEARTBEAT_REJECTED");
            }
        }
    }

    public VelocityBackendWatch watchProtectedBackend(Channel frontend, Channel backend, ChannelHandler connection,
                                                       VelocityRouteClosure closure, long epoch,
                                                       boolean link, boolean simulation, boolean authority) {
        requirePinnedVelocity();
        try {
            var heartbeat = link && backend.isActive()
                    ? new VelocityBackendHeartbeat(connection.getClass().getClassLoader(), logger) : null;
            var watch = VelocityBackendWatch.bind(frontend, backend, connection, logger,
                    () -> closure.request(frontend, epoch, null));
            if (heartbeat != null) {
                var pipeline = backend.pipeline();
                pipeline.addBefore(pipeline.context(connection).name(), "failguard-route-heartbeat", heartbeat);
            }
            closure.supervise(frontend, backend, epoch, heartbeat, simulation, authority);
            return watch;
        } catch (ReflectiveOperationException | LinkageError incompatible) {
            throw new IllegalStateException("Pinned Velocity backend binding is unavailable", incompatible);
        }
    }

    private void requirePinnedVelocity() {
        if (!runtimeQualified) {
            throw new IllegalStateException("Protected routing requires qualified stock Velocity 4.3.1 build 45");
        }
    }

    private synchronized void qualifyPinnedVelocity() throws IOException {
        if (runtimeQualified) {
            return;
        }
        var runtime = proxy.getVersion();
        if (!"Velocity".equals(runtime.getName()) || !"4.3.1".equals(runtime.getVersion())) {
            throw new UnsupportedRuntime("Protected routing requires stock Velocity 4.3.1 build 45");
        }
        try {
            var origin = proxy.getClass().getProtectionDomain().getCodeSource();
            if (origin == null) {
                throw new UnsupportedRuntime("Stock Velocity runtime has no code source");
            }
            var archive = Path.of(origin.getLocation().toURI()).toRealPath();
            if (!Files.isRegularFile(archive) || Files.size(archive) != VELOCITY_BYTES) {
                throw new UnsupportedRuntime("Stock Velocity runtime archive has an unexpected length");
            }
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(archive)) {
                byte[] buffer = new byte[64 * 1024];
                long remaining = VELOCITY_BYTES;
                while (remaining > 0) {
                    int count = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (count < 0) {
                        throw new IOException("Stock Velocity runtime ended during digest verification");
                    }
                    digest.update(buffer, 0, count);
                    remaining -= count;
                }
                if (input.read() != -1 || !HexFormat.of().formatHex(digest.digest()).equals(VELOCITY_4_3_1_BUILD_45)) {
                    throw new UnsupportedRuntime("Stock Velocity runtime archive digest mismatch");
                }
            }
            runtimeQualified = true;
        } catch (URISyntaxException | NoSuchAlgorithmException incompatible) {
            throw new IOException("Could not qualify the pinned Velocity runtime", incompatible);
        }
    }

    LocalStatus localStatus() {
        return new LocalStatus(version, LocalStatus.Platform.VELOCITY,
                Duration.ofNanos(System.nanoTime() - startedNanos), proxy.getPlayerCount());
    }

    private void showBootBanner() {
        var console = proxy.getConsoleCommandSource();
        var scheduler = proxy.getScheduler();
        console.sendMessage(FetchDisplay.bootPhase(false));
        scheduler.buildTask(this, () -> {
            var lines = FetchDisplay.boot(localStatus(), Runtime.version().feature());
            int middle = lines.size() / 2;
            lines.subList(0, middle).forEach(console::sendMessage);
            scheduler.buildTask(this, () -> {
                lines.subList(middle, lines.size()).forEach(console::sendMessage);
                scheduler.buildTask(this, () -> console.sendMessage(FetchDisplay.bootPhase(true)))
                        .delay(Duration.ofMillis(150)).schedule();
            }).delay(Duration.ofMillis(150)).schedule();
        }).delay(Duration.ofMillis(150)).schedule();
    }
}
