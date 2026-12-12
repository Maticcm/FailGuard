package com.maticcm.failguard.velocity;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import java.lang.reflect.Method;
import org.slf4j.Logger;

/** Observes unexpected loss of the exact protected backend connection on its event loop. */
public final class VelocityBackendWatch extends ChannelInboundHandlerAdapter {
    private final Channel frontend;
    private final ChannelHandler connection;
    private final Method knownDisconnect;
    private final Logger logger;
    private final Runnable withdraw;
    private volatile boolean lost;

    private VelocityBackendWatch(Channel frontend, ChannelHandler connection, Method knownDisconnect, Logger logger,
                                 Runnable withdraw) {
        this.frontend = frontend;
        this.connection = connection;
        this.knownDisconnect = knownDisconnect;
        this.logger = logger;
        this.withdraw = withdraw;
    }

    static VelocityBackendWatch bind(Channel frontend, Channel backend, ChannelHandler connection, Logger logger,
                                     Runnable withdraw)
            throws ReflectiveOperationException {
        if (frontend == backend || !backend.eventLoop().inEventLoop()) {
            throw new IllegalStateException("Protected backend binding requires its owning event loop");
        }
        var type = Class.forName("com.velocitypowered.proxy.connection.MinecraftConnection", false,
                connection.getClass().getClassLoader());
        var channel = type.getMethod("getChannel");
        var knownDisconnect = type.getMethod("isKnownDisconnect");
        if (!type.isInstance(connection) || channel.getReturnType() != Channel.class
                || knownDisconnect.getReturnType() != boolean.class || channel.invoke(connection) != backend) {
            throw new IllegalStateException("Protected backend connection binding is incompatible");
        }
        var watch = new VelocityBackendWatch(frontend, connection, knownDisconnect, logger, withdraw);
        if (!backend.isActive()) {
            watch.observeLoss();
        } else {
            var context = backend.pipeline().context(connection);
            if (context == null) {
                throw new IllegalStateException("Protected backend is missing its native connection handler");
            }
            backend.pipeline().addBefore(context.name(), "failguard-backend-watch", watch);
        }
        return watch;
    }

    public boolean lost() {
        return lost;
    }

    @Override
    public void channelInactive(ChannelHandlerContext context) {
        observeLoss();
        context.fireChannelInactive();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
        observeLoss();
        context.fireExceptionCaught(cause);
    }

    private void observeLoss() {
        if (lost || !frontend.isActive()) {
            return;
        }
        try {
            if ((boolean) knownDisconnect.invoke(connection)) {
                return;
            }
        } catch (ReflectiveOperationException incompatible) {
            logger.warn("Could not qualify the pinned backend disconnect state", incompatible);
        }
        lost = true;
        logger.info("M6_PROXY_PRIMARY_TRANSPORT_LOST");
        withdraw.run();
    }
}
