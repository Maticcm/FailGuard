package com.maticcm.failguard.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.plugin.Plugin;
import org.slf4j.Logger;

@Plugin(id = "failguard", name = "FailGuard", version = "0.1.0-SNAPSHOT")
public final class FailGuardVelocity {
    private final Logger logger;

    @Inject
    public FailGuardVelocity(Logger logger) {
        this.logger = logger;
    }

    @Subscribe
    public void onProxyInitialize(ProxyInitializeEvent event) {
        logger.info("FailGuard Velocity loaded. Cluster routing is unavailable in this build.");
    }
}
