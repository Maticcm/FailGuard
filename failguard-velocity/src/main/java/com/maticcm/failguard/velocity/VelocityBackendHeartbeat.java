package com.maticcm.failguard.velocity;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufHolder;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.ReferenceCountUtil;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;

/** Bounded nonce round trips on the exact protected backend connection. */
final class VelocityBackendHeartbeat extends ChannelInboundHandlerAdapter {
    static final String CHANNEL = "failguard:route_alive";
    private static final long DEADLINE_NANOS = Duration.ofSeconds(2).toNanos();
    private final Logger logger;
    private final Class<?> packet;
    private final Constructor<?> constructor;
    private final Method identifier;
    private volatile long lastContact;
    private volatile boolean verified;
    private UUID pending;
    private ScheduledFuture<?> timer;

    VelocityBackendHeartbeat(ClassLoader loader, Logger logger) throws ReflectiveOperationException {
        this.logger = logger;
        packet = Class.forName("com.velocitypowered.proxy.protocol.packet.PluginMessagePacket", false, loader);
        constructor = packet.getConstructor(String.class, ByteBuf.class);
        identifier = packet.getMethod("getChannel");
        if (!ByteBufHolder.class.isAssignableFrom(packet) || identifier.getReturnType() != String.class) {
            throw new NoSuchMethodException("Unexpected pinned Velocity payload binding");
        }
    }

    @Override
    public void handlerAdded(ChannelHandlerContext context) {
        lastContact = System.nanoTime();
        timer = context.executor().scheduleWithFixedDelay(() -> send(context), 0, 250, TimeUnit.MILLISECONDS);
    }

    private void send(ChannelHandlerContext context) {
        if (pending != null || !context.channel().isActive() || !context.channel().isWritable()) {
            return;
        }
        pending = UUID.randomUUID();
        var data = context.alloc().buffer(16, 16);
        data.writeLong(pending.getMostSignificantBits());
        data.writeLong(pending.getLeastSignificantBits());
        Object message;
        try {
            message = constructor.newInstance(CHANNEL, data);
        } catch (ReflectiveOperationException incompatible) {
            data.release();
            context.channel().close();
            return;
        }
        context.channel().writeAndFlush(message);
    }

    @Override
    public void channelRead(ChannelHandlerContext context, Object message) throws ReflectiveOperationException {
        if (message.getClass() != packet || !CHANNEL.equals(identifier.invoke(message))) {
            context.fireChannelRead(message);
            return;
        }
        try {
            var data = ((ByteBufHolder) message).content();
            if (pending != null && !timedOut() && data.readableBytes() == 16
                    && data.readLong() == pending.getMostSignificantBits()
                    && data.readLong() == pending.getLeastSignificantBits()) {
                lastContact = System.nanoTime();
                pending = null;
                if (!verified) {
                    verified = true;
                    logger.info("M6_PROXY_ROUTE_HEARTBEAT_VERIFIED");
                }
            }
        } finally {
            ReferenceCountUtil.release(message);
        }
    }

    boolean timedOut() {
        return System.nanoTime() - lastContact >= DEADLINE_NANOS;
    }

    boolean current() {
        return verified && !timedOut();
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext context) {
        if (timer != null) {
            timer.cancel(false);
        }
    }
}
