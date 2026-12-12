package com.maticcm.failguard.paper;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.PromiseCombiner;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.logging.Logger;

/** Holds detached encoded gameplay output until the caller verifies the serving route permit. */
public final class EncodedOutputHold extends ChannelOutboundHandlerAdapter {
    public static final String ENCODER = "encoder";
    private static final int MAX_PACKETS = 1024;
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private record Held(byte[] bytes, ChannelPromise promise) { }

    private final ArrayDeque<Held> held = new ArrayDeque<>();
    private final Logger logger;
    private final Channel channel;
    private final ChannelHandler encoder;
    private int heldBytes;
    private long copyNanos;
    private boolean armed;
    private boolean failed;
    private boolean batchBound;
    private ChannelPromise routeHeartbeat;
    private volatile Batch currentBatch;

    /** A single captured packet batch on this channel. */
    public static final class Batch {
        final EncodedOutputHold hold;
        final long sequence;

        private Batch(EncodedOutputHold hold, long sequence) {
            this.hold = hold;
            this.sequence = sequence;
        }
    }

    EncodedOutputHold(Logger logger, Channel channel, ChannelHandler encoder) {
        this.logger = logger;
        this.channel = Objects.requireNonNull(channel);
        this.encoder = Objects.requireNonNull(encoder);
    }

    public void arm() {
        if (!isUsable() || armed) {
            throw new IllegalStateException("Output hold cannot be armed");
        }
        armed = true;
        batchBound = false;
    }

    public boolean isArmed() {
        return armed;
    }

    public int size() {
        return held.size();
    }

    public String metrics() {
        return "packets=" + held.size() + " bytes=" + heldBytes + " copyNanos=" + copyNanos;
    }

    public boolean isUsable() {
        return channel.eventLoop().inEventLoop() && channel.isActive() && !failed && sameEncoder()
                && channel.pipeline().context(this) != null;
    }

    /** Binds the active capture to its logical sequence on the connection event loop. */
    public Batch bindBatch(long sequence) {
        if (!isUsable() || !armed || held.isEmpty() || batchBound || sequence < 1) {
            throw new IllegalStateException("Output hold cannot bind a protected batch");
        }
        batchBound = true;
        var batch = new Batch(this, sequence);
        currentBatch = batch;
        return batch;
    }

    Channel channel() {
        return channel;
    }

    /** Writes the bound proxy heartbeat through the same encoder without releasing held effects. */
    void writeRouteHeartbeat(Object packet) {
        if (!isUsable() || routeHeartbeat != null) {
            throw new IllegalStateException("Protected heartbeat has no qualified output path");
        }
        var promise = channel.newPromise();
        routeHeartbeat = promise;
        try {
            channel.writeAndFlush(packet, promise);
            if (routeHeartbeat != null || (promise.isDone() && !promise.isSuccess())) {
                throw new IllegalStateException("Protected heartbeat did not reach the pinned encoder");
            }
        } finally {
            routeHeartbeat = null;
        }
    }

    boolean isCurrentBatch(Batch batch) {
        return currentBatch == batch;
    }

    /** Caller must verify the permit for this exact held batch before calling on the event loop. */
    int drain(Batch batch, int prefixLength, ChannelPromise completion) {
        if (!isUsable() || !armed || held.isEmpty() || !isCurrentBatch(batch)) {
            throw new IllegalStateException("No active output hold to drain");
        }
        var context = channel.pipeline().context(this);
        if (prefixLength < 0 || prefixLength >= held.size()) {
            throw new IllegalStateException("Partial drain must leave packets held");
        }
        currentBatch = null;
        int count = prefixLength == 0 ? held.size() : prefixLength;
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
        if (prefixLength == 0) {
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
        if (promise == routeHeartbeat && message instanceof ByteBuf encoded && encoded.isReadable() && isUsable()) {
            routeHeartbeat = null;
            context.write(message, promise);
            return;
        }
        if (!failed && !armed) {
            context.write(message, promise);
            return;
        }
        if (!failed && !sameEncoder()) {
            reject(context, message, promise, "M6_OUTPUT_REJECTED cause=protocol configuring="
                    + (context.pipeline().get("outbound_config") != null));
            return;
        }
        if (failed || !(message instanceof ByteBuf encoded) || !encoded.isReadable()) {
            reject(context, message, promise, "M6_OUTPUT_REJECTED cause=unsupported");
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

    private boolean sameEncoder() {
        return channel.pipeline().get(ENCODER) == encoder;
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
        currentBatch = null;
        while (!held.isEmpty()) {
            held.removeFirst().promise().tryFailure(closed);
        }
        heldBytes = 0;
    }
}
