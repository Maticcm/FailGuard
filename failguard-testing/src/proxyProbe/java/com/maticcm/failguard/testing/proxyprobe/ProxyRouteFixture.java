package com.maticcm.failguard.testing.proxyprobe;

import com.google.inject.Inject;
import com.maticcm.failguard.database.OwnershipStore;
import com.maticcm.failguard.database.ProxyBootStore;
import com.maticcm.failguard.database.RouteClosureStore;
import com.maticcm.failguard.database.RouteReadinessStore;
import com.maticcm.failguard.database.RouteSuccessorStore;
import com.maticcm.failguard.database.SimulationHealthStore;
import com.maticcm.failguard.database.SqlFailures;
import com.maticcm.failguard.storage.CommittedHead;
import com.maticcm.failguard.velocity.FailGuardVelocity;
import com.maticcm.failguard.velocity.VelocityReleaseService;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Dependency;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.proxy.connection.MinecraftConnection;
import com.velocitypowered.proxy.connection.client.ConnectedPlayer;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import net.kyori.adventure.text.Component;
import org.mariadb.jdbc.MariaDbDataSource;
import org.slf4j.Logger;

/** Loopback-only test harness for one player, one route and a forced reconnect. */
@Plugin(id = "failguard-proxy-probe", name = "FailGuard Proxy Probe", version = "0.1.0-SNAPSHOT",
        dependencies = @Dependency(id = "failguard"))
public final class ProxyRouteFixture {
    private static final Duration FRESH_PROCESS_AGE = Duration.ofSeconds(1);
    private static final Duration STALLED_PROCESS_AGE = Duration.ofSeconds(2);
    private static final Duration STALLED_SIMULATION_AGE = Duration.ofSeconds(2);
    private final ProxyServer proxy;
    private final Logger logger;
    private final Path directory = Path.of(System.getProperty("failguard.fixture.directory"));
    private final UUID stream = UUID.fromString(System.getProperty("failguard.fixture.stream"));
    private final UUID proxySession = UUID.fromString(System.getProperty("failguard.fixture.proxySession"));
    private final boolean acceptsClosedFrontend = Boolean.getBoolean("failguard.fixture.crashAfterDrain");
    private final String boundary = System.getProperty("failguard.fixture.boundary");
    private final boolean watchHealth = "proxy-stall".equals(boundary) || "proxy-process-stall".equals(boundary);
    private final boolean watchLink = "proxy-link-partition".equals(boundary);
    private final boolean watchAuthority = "proxy-database-outage".equals(boundary)
            || "shared-database-outage".equals(boundary) || "proxy-ambiguous-database".equals(boundary)
            || "proxy-rollback-database".equals(boundary);
    private final boolean preownershipRestart = "proxy-preownership-restart".equals(boundary);
    private final boolean preclosureRestart = "proxy-preclosure-restart".equals(boundary);
    private final boolean unreleasedRestart = "proxy-unreleased-restart".equals(boundary);
    private final boolean serialTransfers = "proxy-serial-transfers".equals(boundary);
    private final boolean activeRestart = "proxy-active-restart".equals(boundary)
            || "proxy-prefix-restart".equals(boundary) || preownershipRestart || preclosureRestart || unreleasedRestart;
    private final boolean restartRecovery = activeRestart || "proxy-restart".equals(boundary)
            || "proxy-repeat-restart".equals(boundary);
    private OwnershipStore ownership;
    private RouteClosureStore closures;
    private RouteReadinessStore readiness;
    private VelocityReleaseService release;
    private SimulationHealthStore health;
    private PrivateKey closureKey;
    private FileLock custody;
    private String route;
    private Channel admitted;
    private Channel watchedFrontend;
    private MinecraftConnection watchedPrimary;
    private BackendRouteHeartbeat routeHeartbeat;
    private boolean revoked;
    private final AtomicBoolean polling = new AtomicBoolean();
    private final AtomicBoolean rejectedClientHeartbeat = new AtomicBoolean();
    private volatile boolean failed;
    private CommittedHead releasedHead;
    private OwnershipStore.Fence authorizedOwner;
    private RouteClosureStore.Proof pendingClosure;
    private RouteSuccessorStore restartClosure;
    private OwnershipStore.Fence restartOwner;
    private volatile boolean primaryTransportLost;

    @Inject
    public ProxyRouteFixture(ProxyServer proxy, Logger logger) {
        this.proxy = proxy;
        this.logger = logger;
    }

    @Subscribe
    public void initialize(ProxyInitializeEvent event) {
        try {
            var database = new MariaDbDataSource(Objects.requireNonNull(System.getenv("FAILGUARD_TEST_MARIADB_URL")));
            database.setUser(Objects.requireNonNull(System.getenv("FAILGUARD_TEST_MARIADB_USER")));
            database.setPassword(Objects.requireNonNull(System.getenv("FAILGUARD_TEST_MARIADB_PASSWORD")));
            var credentials = KeyStore.getInstance("PKCS12");
            char[] password = "fixture-only".toCharArray();
            try (var input = Files.newInputStream(directory.resolve("proxy.p12"))) {
                credentials.load(input, password);
            }
            closureKey = (PrivateKey) credentials.getKey("local", password);
            var proxyKey = credentials.getCertificate("local").getPublicKey();
            ProxyBootStore.Proof boot = null;
            if (restartRecovery) {
                if (!acquireCustody()) {
                    logger.info("M6_PROXY_CUSTODY_BUSY");
                    return;
                }
                boot = claimBoot(database, proxyKey);
            }
            ownership = new OwnershipStore(database);
            if (watchHealth) {
                health = new SimulationHealthStore(database);
            }
            if (watchLink) {
                proxy.getChannelRegistrar().register(MinecraftChannelIdentifier.from(BackendRouteHeartbeat.CHANNEL));
            }
            closures = new RouteClosureStore(database, proxySession, proxyKey);
            var installed = (FailGuardVelocity) proxy.getPluginManager().getPlugin("failguard").orElseThrow()
                    .getInstance().orElseThrow();
            release = installed.protectedReleaseService(database, proxySession, proxyKey, closureKey);
            if (release.getClass().getClassLoader() != installed.getClass().getClassLoader()) {
                throw new IllegalStateException("Release authority was not loaded from the Velocity plugin");
            }
            var standbyTrust = KeyStore.getInstance("PKCS12");
            try (var input = Files.newInputStream(directory.resolve("standby-cert.p12"))) {
                standbyTrust.load(input, password);
            }
            readiness = new RouteReadinessStore(database, proxySession,
                    standbyTrust.getCertificate("peer").getPublicKey(), proxyKey);
            var recordedOwner = ownership.recordedOwner(stream);
            synchronized (this) {
                if (recordedOwner.isEmpty() && (boot == null || boot.generation() == 1)) {
                    route = "primary";
                } else if (activeRestart && boot != null && boot.generation() == 2
                        && recordedOwner.filter(owner -> owner.epoch() == 1).isPresent()) {
                    restartClosure = unreleasedRestart
                            ? RouteSuccessorStore.afterUnreleasedCommit(database, boot.predecessor(), boot.session(), proxyKey)
                            : new RouteSuccessorStore(database, boot.predecessor(), boot.session(), proxyKey);
                    restartOwner = recordedOwner.orElseThrow();
                    logger.info("M6_PROXY_BOOT_SUCCESSOR");
                } else if (preclosureRestart && boot != null && boot.generation() == 3
                        && recordedOwner.filter(owner -> owner.epoch() == 1).isPresent()) {
                    var original = UUID.fromString(System.getProperty("failguard.fixture.originalProxySession"));
                    restartClosure = RouteSuccessorStore.afterInterruptedSuccession(database, original, boot.session(),
                            proxyKey);
                    restartOwner = recordedOwner.orElseThrow();
                    logger.info("M6_PROXY_BOOT_AWAITS_ORIGINAL_CLOSURE");
                } else if (preownershipRestart && boot != null && boot.generation() == 3
                        && recordedOwner.filter(owner -> owner.epoch() == 1).isPresent()) {
                    revoked = true;
                    logger.info("M6_PROXY_BOOT_AWAITS_INHERITED_CLOSURE");
                } else if (boot != null && boot.generation() > 1
                        && recordedOwner.filter(owner -> owner.epoch() == 2).isPresent()) {
                    // This boot has no prior frontend. The normal readiness check still governs admission.
                    revoked = true;
                    logger.info("M6_PROXY_BOOT_SUCCESSOR generation={}", boot.generation());
                } else {
                    logger.info("M6_PROXY_RESTART_FENCED");
                }
            }
            proxy.getScheduler().buildTask(this, this::poll).repeat(Duration.ofMillis(200)).schedule();
        } catch (Exception failure) {
            synchronized (this) {
                route = null;
            }
            logger.error("M6_FIXTURE_FAILED could not initialize proxy closure identity", failure);
        }
    }

    private boolean acquireCustody() throws IOException {
        var channel = FileChannel.open(directory.resolve("proxy-custody.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            custody = channel.tryLock(0, 1, false);
            return custody != null;
        } finally {
            if (custody == null) {
                channel.close();
            }
        }
    }

    private ProxyBootStore.Proof claimBoot(MariaDbDataSource database, PublicKey proxyKey) throws SQLException {
        var boots = new ProxyBootStore(database, proxyKey);
        var predecessor = boots.current(stream).map(ProxyBootStore.Proof::session);
        try {
            return boots.claim(stream, proxySession, predecessor, closureKey);
        } catch (SQLException failure) {
            var current = boots.current(stream).filter(proof -> proof.session().equals(proxySession)
                    && proof.predecessor().equals(predecessor.orElse(proxySession)));
            if (current.isPresent()) {
                return current.orElseThrow();
            }
            throw failure;
        }
    }

    @Subscribe
    public void shutdown(ProxyShutdownEvent event) {
        if (custody == null) {
            return;
        }
        Channel frontend;
        synchronized (this) {
            route = null;
            failed = true;
            frontend = admitted;
            admitted = null;
        }
        try {
            if (frontend != null) {
                var closed = frontend.close();
                if (!closed.await(5, TimeUnit.SECONDS) || !closed.isSuccess() || frontend.isOpen()) {
                    logger.warn("Holding proxy custody until JVM exit because the frontend close is incomplete");
                    return;
                }
            }
            custody.channel().close();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (IOException failure) {
            logger.warn("Could not close the proxy custody channel", failure);
        }
    }

    @Subscribe
    public void watchEstablishedPrimary(ServerPostConnectEvent event) {
        if (!(event.getPlayer() instanceof ConnectedPlayer player)) {
            return;
        }
        var server = player.getConnectedServer();
        if (server == null || !"primary".equals(server.getServerInfo().getName())) {
            return;
        }
        var connection = server.getConnection();
        if (connection == null) {
            return;
        }
        Channel frontend = player.getConnection().getChannel();
        connection.eventLoop().execute(() -> {
            synchronized (this) {
                if (!"primary".equals(route) || admitted != frontend || watchedPrimary == connection) {
                    return;
                }
                watchedFrontend = frontend;
                watchedPrimary = connection;
            }
            if (!connection.getChannel().isActive()) {
                primaryTransportLost(frontend, connection);
                return;
            }
            var pipeline = connection.getChannel().pipeline();
            // Observe transport closure before Velocity's handler can close the frontend.
            pipeline.addBefore(pipeline.context(connection).name(), "failguard-fixture-backend", new ChannelInboundHandlerAdapter() {
                @Override
                public void channelInactive(ChannelHandlerContext context) {
                    primaryTransportLost(frontend, connection);
                    context.fireChannelInactive();
                }

                @Override
                public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
                    primaryTransportLost(frontend, connection);
                    context.fireExceptionCaught(cause);
                }
            });
            if (watchLink) {
                var heartbeat = new BackendRouteHeartbeat(logger);
                pipeline.addBefore(pipeline.context(connection).name(), "failguard-fixture-route-heartbeat", heartbeat);
                synchronized (this) {
                    if (admitted == frontend && watchedPrimary == connection) {
                        routeHeartbeat = heartbeat;
                    }
                }
            }
        });
    }

    @Subscribe
    public void reserveHeartbeatChannel(PluginMessageEvent event) {
        if (watchLink && BackendRouteHeartbeat.CHANNEL.equals(event.getIdentifier().getId())) {
            event.setResult(PluginMessageEvent.ForwardResult.handled());
            if (event.getSource() instanceof Player && rejectedClientHeartbeat.compareAndSet(false, true)) {
                logger.info("M6_PROXY_CLIENT_HEARTBEAT_REJECTED");
            }
        }
    }

    private synchronized void primaryTransportLost(Channel frontend, MinecraftConnection backend) {
        if ("primary".equals(route) && admitted == frontend && watchedPrimary == backend && frontend.isActive()
                && !backend.isKnownDisconnect() && !primaryTransportLost) {
            primaryTransportLost = true;
            logger.info("M6_PROXY_PRIMARY_TRANSPORT_LOST");
        }
    }

    @Subscribe
    public synchronized void preConnect(ServerPreConnectEvent event) {
        boolean routeClosed = route == null || failed || (restartRecovery && (custody == null || !custody.isValid()))
                || ("primary".equals(route) && primaryTransportLost);
        if (routeClosed || !(event.getPlayer() instanceof ConnectedPlayer player)
                || !player.getUsername().equals("FailGuardProbe")) {
            event.setResult(ServerPreConnectEvent.ServerResult.denied());
            if (routeClosed) {
                logger.info("M6_PROXY_READINESS_DENIED");
                event.getPlayer().disconnect(Component.text("Recovered checkpoint is not ready"));
            }
            return;
        }
        var channel = player.getConnection().getChannel();
        if (admitted != null && admitted != channel && admitted.isOpen()) {
            event.setResult(ServerPreConnectEvent.ServerResult.denied());
            return;
        }
        admitted = channel;
        event.setResult(ServerPreConnectEvent.ServerResult.allowed(proxy.getServer(route).orElseThrow()));
    }

    private void poll() {
        if (!polling.compareAndSet(false, true)) {
            return;
        }
        try {
            if (failed || !retryPendingClosure() || !publishRestartClosure()) {
                return;
            }
            if (!revoked && (primaryTransportLost || Files.exists(directory.resolve("revoke-proxy-route"))
                    || backendStalled() || backendLinkTimedOut())) {
                revoke();
                return;
            }
            if (watchAuthority && authorizedOwner != null && !revoked) {
                checkServingAuthority();
            }
            if (!revoked || failed) {
                if (!failed && !unreleasedRestart && (releasedHead == null || serialTransfers)) {
                    authorizeRelease();
                }
                return;
            }
            boolean eligible = readiness.current(stream).isPresent();
            Channel stale = null;
            synchronized (this) {
                if (failed) {
                    return;
                }
                if (eligible && route == null) {
                    route = "standby";
                    logger.info("M6_PROXY_STANDBY_ROUTE");
                } else if (!eligible && "standby".equals(route)) {
                    route = null;
                    stale = admitted;
                    admitted = null;
                    failed = true;
                }
            }
            if (stale != null) {
                stale.close();
            }
        } catch (SQLException failure) {
            failClosed(failure);
        } finally {
            polling.set(false);
        }
    }

    private boolean publishRestartClosure() throws SQLException {
        if (restartOwner == null) {
            return true;
        }
        if (custody == null || !custody.isValid()) {
            throw new SQLException("Successor lost its exclusive proxy custody");
        }
        if (!Files.exists(directory.resolve("verify-active-restart-closure"))) {
            return false;
        }
        try {
            restartClosure.publish(restartOwner, closureKey);
        } catch (SQLException failure) {
            if (!restartClosure.hasPublished(restartOwner)) {
                throw failure;
            }
        }
        restartOwner = null;
        revoked = true;
        logger.info("M6_PROXY_SUCCESSOR_ROUTE_CLOSED");
        return true;
    }

    private synchronized boolean backendLinkTimedOut() {
        if (!"primary".equals(route) || admitted == null || watchedFrontend != admitted || !admitted.isActive()
                || watchedPrimary == null
                || !watchedPrimary.getChannel().isActive() || routeHeartbeat == null || !routeHeartbeat.timedOut()) {
            return false;
        }
        logger.info("M6_PROXY_PRIMARY_LINK_TIMED_OUT");
        return true;
    }

    private boolean backendStalled() throws SQLException {
        synchronized (this) {
            if (health == null || !"primary".equals(route) || admitted == null || watchedFrontend != admitted
                    || !admitted.isActive()
                    || watchedPrimary == null || !watchedPrimary.getChannel().isActive()) {
                return false;
            }
        }
        // Telemetry must remain readable while a suspended owner holds an uncommitted SQL row lock.
        if (authorizedOwner == null) {
            return false;
        }
        var observation = health.observe(authorizedOwner).orElse(null);
        if (observation == null) {
            return false;
        }
        if (observation.processAge().isNegative() || observation.simulationAge().isNegative()) {
            throw new SQLException("Database time precedes the active health observation");
        }
        if (observation.simulationAge().compareTo(STALLED_SIMULATION_AGE) < 0) {
            return false;
        }
        if (observation.processAge().compareTo(STALLED_PROCESS_AGE) >= 0) {
            logger.info("M6_PROXY_PRIMARY_PROCESS_STALLED processAgeMs={} simulationAgeMs={} tick={}",
                    observation.processAge().toMillis(), observation.simulationAge().toMillis(), observation.completedTick());
            return true;
        }
        if (observation.processAge().compareTo(FRESH_PROCESS_AGE) <= 0) {
            logger.info("M6_PROXY_PRIMARY_SIMULATION_STALLED processAgeMs={} simulationAgeMs={} tick={}",
                    observation.processAge().toMillis(), observation.simulationAge().toMillis(), observation.completedTick());
            return true;
        }
        return false;
    }

    private void authorizeRelease() throws SQLException {
        Channel frontend;
        Channel backend;
        synchronized (this) {
            boolean liveLink = !watchLink || (routeHeartbeat != null && routeHeartbeat.verified());
            if (!"primary".equals(route) || admitted == null || watchedFrontend != admitted || watchedPrimary == null
                    || primaryTransportLost || !liveLink) {
                return;
            }
            frontend = admitted;
            backend = watchedPrimary.getChannel();
        }
        var current = ownership.current(stream).filter(owner -> owner.epoch() == 1
                && (authorizedOwner == null || authorizedOwner.equals(owner)));
        if (current.isPresent()) {
            var owner = current.orElseThrow();
            var grant = release.grant(frontend, backend, owner, Optional.ofNullable(releasedHead));
            if (grant.isPresent()) {
                authorizedOwner = owner;
                releasedHead = grant.get();
                logger.info("M6_PROXY_RELEASE_GRANTED sequence={}", releasedHead.tick());
            }
        }
    }

    private void checkServingAuthority() throws SQLException {
        try {
            if (ownership.current(stream).filter(authorizedOwner::equals).isEmpty()) {
                revoke();
            }
        } catch (SQLException failure) {
            if (!SqlFailures.connectionUnavailable(failure)) {
                throw failure;
            }
            withdrawDuringDatabaseOutage();
        }
    }

    private void withdrawDuringDatabaseOutage() {
        Channel old;
        synchronized (this) {
            if (!"primary".equals(route)) {
                return;
            }
            route = null;
            old = admitted;
        }
        try {
            closeFrontend(old);
            pendingClosure = RouteClosureStore.sign(authorizedOwner, proxySession, closureKey);
            logger.info("M6_PROXY_DATABASE_AUTHORITY_UNAVAILABLE");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            failed = true;
            logger.error("M6_FIXTURE_FAILED frontend close interrupted during database loss", stopped);
        } catch (Exception failure) {
            failed = true;
            logger.error("M6_FIXTURE_FAILED frontend close failed during database loss", failure);
        }
    }

    private boolean retryPendingClosure() throws SQLException {
        if (pendingClosure == null) {
            return true;
        }
        try {
            publishClosure(pendingClosure);
            pendingClosure = null;
            return true;
        } catch (SQLException failure) {
            if (!SqlFailures.connectionUnavailable(failure) && !(failure instanceof java.sql.SQLTimeoutException)) {
                throw failure;
            }
            return false;
        }
    }

    private void failClosed(SQLException failure) {
        Channel stale;
        synchronized (this) {
            route = null;
            stale = admitted;
            admitted = null;
            failed = true;
        }
        if (stale != null) {
            stale.close();
        }
        logger.error("M6_FIXTURE_FAILED coordinating the signed route", failure);
    }

    private void revoke() {
        Channel old;
        synchronized (this) {
            if (!"primary".equals(route)) {
                return;
            }
            route = null;
            old = admitted;
        }
        try {
            closeFrontend(old);
            var servingOwner = authorizedOwner == null ? ownership.recordedOwner(stream).orElseThrow() : authorizedOwner;
            pendingClosure = RouteClosureStore.sign(servingOwner, proxySession, closureKey);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            logger.error("M6_FIXTURE_FAILED proxy route close interrupted", stopped);
        } catch (Exception failure) {
            logger.error("M6_FIXTURE_FAILED proxy route close failed", failure);
        }
    }

    private void closeFrontend(Channel old) throws InterruptedException {
        if (old == null || (!old.isOpen() && !acceptsClosedFrontend)) {
            throw new IllegalStateException("No live primary client route to revoke");
        }
        // Close on the frontend's event loop and wait for confirmation on the scheduler thread.
        var closed = old.close();
        if (!closed.await(5, TimeUnit.SECONDS) || !closed.isSuccess() || old.isOpen()) {
            throw new IllegalStateException("Could not close the old client socket");
        }
    }

    private void publishClosure(RouteClosureStore.Proof proof) throws SQLException {
        try {
            closures.publish(proof);
        } catch (SQLException failure) {
            if (!closures.hasPublished(proof)) {
                throw failure;
            }
        }
        synchronized (this) {
            admitted = null;
            revoked = true;
        }
        logger.info("M6_PROXY_ROUTE_REVOKED");
    }
}
