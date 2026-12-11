package com.maticcm.failguard.velocity;

import com.google.inject.Inject;
import com.maticcm.failguard.common.diagnostics.FetchDisplay;
import com.maticcm.failguard.common.diagnostics.LocalStatus;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.proxy.ProxyServer;
import java.io.IOException;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;

@Plugin(id = "failguard", name = "FailGuard", version = "0.1.0-SNAPSHOT")
public final class FailGuardVelocity {
    private final ProxyServer proxy;
    private final Logger logger;
    private long startedNanos;
    private String version;

    @Inject
    public FailGuardVelocity(ProxyServer proxy, Logger logger) {
        this.proxy = proxy;
        this.logger = logger;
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
    }

    public VelocityReleaseService protectedReleaseService(DataSource database, UUID proxySession,
                                                           PublicKey proxyKey, PrivateKey signingKey) {
        requirePinnedVelocity();
        return new VelocityReleaseService(database, proxySession, proxyKey, signingKey);
    }

    public VelocityRouteClosure protectedRouteClosure(DataSource database, UUID proxySession,
                                                       PublicKey proxyKey, PrivateKey signingKey) {
        requirePinnedVelocity();
        return new VelocityRouteClosure(database, proxySession, proxyKey, signingKey);
    }

    public Optional<VelocityBootCustody> claimProtectedBoot(DataSource database, Path directory, UUID stream,
                                                            UUID proxySession, PublicKey proxyKey, PrivateKey key)
            throws IOException, SQLException {
        requirePinnedVelocity();
        return VelocityBootCustody.claim(database, directory, stream, proxySession, proxyKey, key);
    }

    private void requirePinnedVelocity() {
        var runtime = proxy.getVersion();
        if (!"Velocity".equals(runtime.getName()) || !"4.3.1".equals(runtime.getVersion())) {
            throw new IllegalStateException("Protected routing requires Velocity 4.3.1");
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
