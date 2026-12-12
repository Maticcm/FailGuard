package com.maticcm.failguard.velocity;

import com.maticcm.failguard.database.OwnershipStore;
import com.velocitypowered.api.event.EventTask;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import java.lang.reflect.Method;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;
import net.kyori.adventure.text.Component;
import org.slf4j.Logger;

/** Admits one configured frontend during the first boot and binds its actual stock backend. */
public final class VelocityProtectedAdmission {
    private final FailGuardVelocity plugin;
    private final VelocityBootCustody custody;
    private final VelocityRouteClosure closure;
    private final VelocityStandbyAdmission standby;
    private final RegisteredServer primary;
    private final UUID playerId;
    private final boolean primaryAtBoot;
    private final boolean link;
    private final boolean simulation;
    private final boolean authority;
    private final Logger logger;
    private final Method frontendConnection;
    private final Method backendConnection;
    private final Method channel;
    private Channel admitted;
    private boolean bound;
    private boolean stopped;

    VelocityProtectedAdmission(FailGuardVelocity plugin, DataSource database, VelocityBootCustody custody,
                               VelocityRouteClosure closure, VelocityStandbyAdmission standby, RegisteredServer primary,
                               UUID playerId, boolean configured, boolean link, boolean simulation, boolean authority, Logger logger,
                               ClassLoader host) throws ReflectiveOperationException, SQLException {
        this.plugin = plugin;
        this.custody = custody;
        this.closure = closure;
        this.standby = standby;
        this.primary = primary;
        this.playerId = Objects.requireNonNull(playerId);
        var recorded = new OwnershipStore(database).recordedOwner(custody.proof().stream());
        this.primaryAtBoot = custody.proof().generation() == 1
                && (recorded.isEmpty() || (configured && recorded.orElseThrow().epoch() == 1));
        this.link = link;
        this.simulation = simulation;
        this.authority = authority;
        this.logger = logger;
        var connection = Class.forName("com.velocitypowered.proxy.connection.MinecraftConnection", false, host);
        var player = Class.forName("com.velocitypowered.proxy.connection.client.ConnectedPlayer", false, host);
        var server = Class.forName("com.velocitypowered.proxy.connection.backend.VelocityServerConnection", false, host);
        frontendConnection = player.getMethod("getConnection");
        backendConnection = server.getMethod("getConnection");
        channel = connection.getMethod("getChannel");
        if (frontendConnection.getReturnType() != connection || backendConnection.getReturnType() != connection
                || channel.getReturnType() != Channel.class || !ChannelHandler.class.isAssignableFrom(connection)) {
            throw new IllegalStateException("Pinned Velocity admission binding is incompatible");
        }
    }

    @Subscribe
    public synchronized EventTask preConnect(ServerPreConnectEvent event) {
        if (stopped || !playerId.equals(event.getPlayer().getUniqueId()) || !custody.isValid()) {
            deny(event);
            return null;
        }
        try {
            var frontend = (Channel) channel.invoke(frontendConnection.invoke(event.getPlayer()));
            if (!frontend.isActive()) {
                deny(event);
                return null;
            }
            if (primaryAtBoot && closure.publication() == VelocityRouteClosure.Publication.IDLE) {
                if (admitted != null) {
                    event.setResult(ServerPreConnectEvent.ServerResult.denied());
                    return null;
                }
                admitted = frontend;
                event.setResult(ServerPreConnectEvent.ServerResult.allowed(primary));
                return null;
            }
            return standby.admit(event, frontend);
        } catch (ReflectiveOperationException | RuntimeException incompatible) {
            deny(event);
            logger.warn("Could not identify the pinned Velocity frontend ({})", incompatible.getClass().getSimpleName());
            return null;
        }
    }

    @Subscribe
    public void postConnect(ServerPostConnectEvent event) {
        if (!playerId.equals(event.getPlayer().getUniqueId())) {
            return;
        }
        Channel frontend = null;
        try {
            frontend = (Channel) channel.invoke(frontendConnection.invoke(event.getPlayer()));
            synchronized (this) {
                if (stopped || frontend != admitted) {
                    return;
                }
            }
            var current = event.getPlayer().getCurrentServer().orElseThrow();
            if (!primary.equals(current.getServer())) {
                throw new IllegalStateException("Protected frontend connected to an unexpected backend");
            }
            var connection = (ChannelHandler) backendConnection.invoke(current);
            var backend = (Channel) channel.invoke(connection);
            var captured = frontend;
            backend.eventLoop().execute(() -> bind(captured, backend, connection));
        } catch (ReflectiveOperationException | RuntimeException incompatible) {
            if (frontend != null) {
                frontend.close();
            } else {
                event.getPlayer().disconnect(Component.text("Protected backend is unavailable"));
            }
            logger.warn("Could not identify the pinned Velocity backend ({})", incompatible.getClass().getSimpleName());
        }
    }

    private synchronized void bind(Channel frontend, Channel backend, ChannelHandler connection) {
        if (stopped || bound || frontend != admitted || !frontend.isActive()
                || closure.publication() != VelocityRouteClosure.Publication.IDLE || !custody.isValid()) {
            return;
        }
        try {
            plugin.watchProtectedBackend(frontend, backend, connection, closure, 1, link, simulation, authority);
            bound = true;
        } catch (RuntimeException incompatible) {
            frontend.close();
            logger.warn("Could not bind the protected Velocity backend ({})", incompatible.getClass().getSimpleName());
        }
    }

    private void deny(ServerPreConnectEvent event) {
        event.setResult(ServerPreConnectEvent.ServerResult.denied());
        logger.info("M6_PROXY_READINESS_DENIED");
        event.getPlayer().disconnect(Component.text("Recovered checkpoint is not ready"));
    }

    /** Returns the admitted frontend so the custody owner can close it before releasing the lock. */
    public synchronized Channel stopAdmission() {
        stopped = true;
        return admitted;
    }

    /** Retires the current prepared route without admitting another primary frontend in this boot. */
    public synchronized void withdrawPrimary() {
        if (!stopped && bound && closure.publication() == VelocityRouteClosure.Publication.IDLE) {
            closure.request(admitted, 1, null);
        }
    }
}
