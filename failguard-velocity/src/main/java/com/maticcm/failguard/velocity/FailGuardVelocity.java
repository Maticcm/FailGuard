package com.maticcm.failguard.velocity;

import com.google.inject.Inject;
import com.maticcm.failguard.common.diagnostics.FetchDisplay;
import com.maticcm.failguard.common.diagnostics.LocalStatus;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.proxy.ProxyServer;
import java.time.Duration;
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
