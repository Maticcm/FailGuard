package com.maticcm.failguard.testing.proxyprobe;

import com.google.inject.Inject;
import com.maticcm.failguard.database.OwnershipStore;
import com.maticcm.failguard.database.RouteClosureStore;
import com.maticcm.failguard.database.RouteReadinessStore;
import com.maticcm.failguard.database.RouteReleaseStore;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.proxy.connection.client.ConnectedPlayer;
import io.netty.channel.Channel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import net.kyori.adventure.text.Component;
import org.mariadb.jdbc.MariaDbDataSource;
import org.slf4j.Logger;

/** Loopback-only test harness for one player, one route and a forced reconnect. */
@Plugin(id = "failguard-proxy-probe", name = "FailGuard Proxy Probe", version = "0.1.0-SNAPSHOT")
public final class ProxyRouteFixture {
    private final ProxyServer proxy;
    private final Logger logger;
    private final Path directory = Path.of(System.getProperty("failguard.fixture.directory"));
    private final UUID stream = UUID.fromString(System.getProperty("failguard.fixture.stream"));
    private final UUID proxySession = UUID.fromString(System.getProperty("failguard.fixture.proxySession"));
    private final boolean acceptsClosedFrontend = Boolean.getBoolean("failguard.fixture.crashAfterDrain");
    private OwnershipStore ownership;
    private RouteClosureStore closures;
    private RouteReadinessStore readiness;
    private RouteReleaseStore permits;
    private PrivateKey closureKey;
    private String route = "primary";
    private Channel admitted;
    private boolean revoked;
    private final AtomicBoolean polling = new AtomicBoolean();
    private boolean failed;
    private boolean releaseGranted;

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
            ownership = new OwnershipStore(database);
            closures = new RouteClosureStore(database, proxySession, credentials.getCertificate("local").getPublicKey());
            permits = new RouteReleaseStore(database, proxySession, credentials.getCertificate("local").getPublicKey());
            var standbyTrust = KeyStore.getInstance("PKCS12");
            try (var input = Files.newInputStream(directory.resolve("standby-cert.p12"))) {
                standbyTrust.load(input, password);
            }
            readiness = new RouteReadinessStore(database, proxySession, standbyTrust.getCertificate("peer").getPublicKey());
            proxy.getScheduler().buildTask(this, this::poll).repeat(Duration.ofMillis(200)).schedule();
        } catch (Exception failure) {
            synchronized (this) {
                route = null;
            }
            logger.error("M6_FIXTURE_FAILED could not initialize proxy closure identity", failure);
        }
    }

    @Subscribe
    public synchronized void preConnect(ServerPreConnectEvent event) {
        if (route == null || !(event.getPlayer() instanceof ConnectedPlayer player)
                || !player.getUsername().equals("FailGuardProbe")) {
            event.setResult(ServerPreConnectEvent.ServerResult.denied());
            if (route == null) {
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
            if (Files.exists(directory.resolve("revoke-proxy-route"))) {
                revoke();
            }
            if (!revoked || failed) {
                if (!failed && acceptsClosedFrontend && !releaseGranted) {
                    authorizeRelease();
                }
                return;
            }
            boolean eligible = readiness.current(stream).isPresent();
            Channel stale = null;
            synchronized (this) {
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

    private void authorizeRelease() throws SQLException {
        Channel frontend;
        synchronized (this) {
            frontend = "primary".equals(route) ? admitted : null;
        }
        if (frontend == null || !frontend.isActive()) {
            return;
        }
        var current = ownership.current(stream);
        if (current.isPresent() && permits.grantCurrentHead(current.orElseThrow(), closureKey)) {
            releaseGranted = true;
            logger.info("M6_PROXY_RELEASE_GRANTED");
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
            if (old == null || (!old.isOpen() && !acceptsClosedFrontend)) {
                throw new IllegalStateException("No live primary client route to revoke");
            }
            var servingOwner = ownership.recordedOwner(stream).orElseThrow();
            // Close the frontend on its own event loop. Wait on the scheduler thread for the close.
            var closed = old.close();
            if (!closed.await(5, TimeUnit.SECONDS) || !closed.isSuccess() || old.isOpen()) {
                throw new IllegalStateException("Could not close the old client socket");
            }
            var proof = RouteClosureStore.sign(servingOwner, proxySession, closureKey);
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
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            logger.error("M6_FIXTURE_FAILED proxy route close interrupted", stopped);
        } catch (Exception failure) {
            logger.error("M6_FIXTURE_FAILED proxy route close failed", failure);
        }
    }
}
