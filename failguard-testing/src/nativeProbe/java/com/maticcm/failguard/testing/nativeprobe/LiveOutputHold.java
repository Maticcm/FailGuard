package com.maticcm.failguard.testing.nativeprobe;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.PromiseCombiner;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayDeque;
import java.util.logging.Logger;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;

/** Bounded, event-loop-confined hold for the connected transfer fixture. */
final class LiveOutputHold extends ChannelOutboundHandlerAdapter {
    static final String ENCODER = "encoder";
    private static final int MAX_PACKETS = 1024;
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private record Held(byte[] bytes, ChannelPromise promise) { }

    private final ArrayDeque<Held> held = new ArrayDeque<>();
    private final Logger logger;
    private final PacketEncoder<?> encoder;
    private int heldBytes;
    private long copyNanos;
    private boolean armed;
    private boolean failed;
    private boolean heartbeat;

    LiveOutputHold(Logger logger, PacketEncoder<?> encoder) {
        this.logger = logger;
        this.encoder = encoder;
    }

    void arm() {
        armed = true;
    }

    boolean isArmed() {
        return armed;
    }

    int size() {
        return held.size();
    }

    String metrics() {
        return "packets=" + held.size() + " bytes=" + heldBytes + " copyNanos=" + copyNanos;
    }

    void replyToProxyProbe(ChannelHandlerContext context, ClientboundCustomPayloadPacket packet) {
        if (!context.executor().inEventLoop() || failed || !sameEncoder(context)) {
            throw new IllegalStateException("Backend probe has no qualified encoder");
        }
        // The reserved fixture response must reach the proxy while gameplay output is held.
        heartbeat = true;
        try {
            context.writeAndFlush(packet);
        } finally {
            heartbeat = false;
        }
    }

    int drain(ChannelHandlerContext context, boolean prefix, ChannelPromise completion) {
        if (!context.executor().inEventLoop() || !context.channel().isActive() || !armed
                || failed || held.isEmpty() || !sameEncoder(context)) {
            throw new IllegalStateException("No active output hold to drain");
        }
        if (prefix && held.size() < 2) {
            throw new IllegalStateException("Partial drain needs at least two held packets");
        }
        int count = prefix ? 1 : held.size();
        var writes = completion == null ? null : new PromiseCombiner(context.executor());
        for (int index = 0; index < count; index++) {
            Held packet = held.removeFirst();
            heldBytes -= packet.bytes().length;
            ChannelPromise promise = packet.promise();
            if (writes != null) {
                promise = promise.unvoid();
                writes.add((Future<?>) promise);
            }
            context.write(Unpooled.wrappedBuffer(packet.bytes()), promise);
        }
        if (!prefix) {
            if (!held.isEmpty()) {
                throw new IllegalStateException("The held queue changed during drain");
            }
            armed = false;
        }
        if (writes != null) {
            writes.finish(completion);
        }
        context.flush();
        return count;
    }

    @Override
    public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
        if (!failed && (!armed || heartbeat)) {
            heartbeat = false;
            context.write(message, promise);
            return;
        }
        if (!failed && !sameEncoder(context)) {
            reject(context, message, promise, "M6_OUTPUT_REJECTED cause=protocol configuring="
                    + (context.pipeline().get("outbound_config") != null));
            return;
        }
        if (failed || !(message instanceof ByteBuf encoded) || !encoded.isReadable()) {
            reject(context, message, promise, "M6_FIXTURE_FAILED Unsupported output while holding encoded packets");
            return;
        }
        int length = encoded.readableBytes();
        if (held.size() >= MAX_PACKETS) {
            reject(context, message, promise, "M6_OUTPUT_REJECTED cause=count attemptedBytes=" + length);
            return;
        }
        if (length > MAX_BYTES - heldBytes) {
            reject(context, message, promise, "M6_OUTPUT_REJECTED cause=bytes attemptedBytes=" + length);
            return;
        }
        long start = System.nanoTime();
        byte[] detached = new byte[length];
        try {
            encoded.getBytes(encoded.readerIndex(), detached);
        } finally {
            encoded.release();
        }
        held.addLast(new Held(detached, promise));
        heldBytes += length;
        copyNanos += System.nanoTime() - start;
    }

    private boolean sameEncoder(ChannelHandlerContext context) {
        return context.pipeline().get(ENCODER) == encoder;
    }

    private void reject(ChannelHandlerContext context, Object message, ChannelPromise promise, String reason) {
        boolean first = !failed;
        failed = true;
        if (first) {
            logger.severe(reason + " " + metrics());
        }
        ReferenceCountUtil.release(message);
        promise.tryFailure(new IllegalStateException(reason));
        context.close();
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext context) {
        var closed = new ClosedChannelException();
        failed = true;
        while (!held.isEmpty()) {
            held.removeFirst().promise().tryFailure(closed);
        }
        heldBytes = 0;
    }
}
