package com.maticcm.failguard.testing.proxyprobe;

import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.proxy.connection.client.ConnectedPlayer;
import io.netty.channel.Channel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;

/** Loopback-only test harness for one player, one route and a forced reconnect. */
@Plugin(id = "failguard-proxy-probe", name = "FailGuard Proxy Probe", version = "0.1.0-SNAPSHOT")
public final class ProxyRouteFixture {
    private final ProxyServer proxy;
    private final Logger logger;
    private final Path directory = Path.of(System.getProperty("failguard.fixture.directory"));
    private final boolean acceptsClosedFrontend = Boolean.getBoolean("failguard.fixture.crashAfterDrain");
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
        proxy.getScheduler().buildTask(this, this::poll).repeat(Duration.ofMillis(100)).schedule();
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
            // Close the frontend on its own event loop. Wait on the scheduler thread for the close.
            var closed = old.close();
            if (!closed.await(5, TimeUnit.SECONDS) || !closed.isSuccess() || old.isOpen()) {
                throw new IllegalStateException("Could not close the old client socket");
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
