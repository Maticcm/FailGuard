package com.maticcm.failguard.testing.proxyprobe;

import com.google.inject.Inject;
import com.maticcm.failguard.database.OwnershipStore;
import com.maticcm.failguard.database.RouteClosureStore;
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
    private PrivateKey closureKey;
    private String route = "primary";
    private Channel admitted;
    private boolean revoked;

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
            proxy.getScheduler().buildTask(this, this::poll).repeat(Duration.ofMillis(100)).schedule();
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
        if (Files.exists(directory.resolve("revoke-proxy-route"))) {
            revoke();
        }
        if (Files.exists(directory.resolve("enable-standby-route"))) {
            synchronized (this) {
                if (revoked && route == null) {
                    route = "standby";
                    logger.info("M6_PROXY_STANDBY_ROUTE");
                }
            }
        }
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
