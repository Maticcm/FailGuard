package com.maticcm.failguard.testing.proxyprobe;

import com.velocitypowered.proxy.protocol.packet.PluginMessagePacket;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.ReferenceCountUtil;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;

/** A bounded round trip on the actual backend socket used by the fixture's single client. */
final class BackendRouteHeartbeat extends ChannelInboundHandlerAdapter {
    static final String CHANNEL = "failguard:fixture_route_alive";
    private static final long DEADLINE_NANOS = Duration.ofSeconds(2).toNanos();
    private final Logger logger;
    private volatile long lastContact;
    private UUID pending;
    private ScheduledFuture<?> timer;
    private volatile boolean verified;

    BackendRouteHeartbeat(Logger logger) {
        this.logger = logger;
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
        context.channel().writeAndFlush(new PluginMessagePacket(CHANNEL, data));
    }

    @Override
    public void channelRead(ChannelHandlerContext context, Object message) {
        if (!(message instanceof PluginMessagePacket packet) || !CHANNEL.equals(packet.getChannel())) {
            context.fireChannelRead(message);
            return;
        }
        try {
            var data = packet.content();
            if (pending != null && data.readableBytes() == 16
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
        long observed = lastContact;
        return observed != 0 && System.nanoTime() - observed >= DEADLINE_NANOS;
    }

    boolean verified() {
        return verified;
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext context) {
        if (timer != null) {
            timer.cancel(false);
        }
    }
}
