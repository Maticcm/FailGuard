package com.maticcm.failguard.testing.nativeprobe;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayDeque;
import java.util.TreeMap;
import java.util.logging.Logger;

/** Bounded, event-loop-confined hold for the connected transfer fixture. */
final class LiveOutputHold extends ChannelOutboundHandlerAdapter {
    private static final int CAPACITY = 1024;
    private record Held(Object message, ChannelPromise promise) { }

    private final ArrayDeque<Held> held = new ArrayDeque<>();
    private final Logger logger;
    private boolean armed;
    private boolean overflowed;

    LiveOutputHold(Logger logger) {
        this.logger = logger;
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

    String packetMix() {
        var counts = new TreeMap<String, Integer>();
        for (Held packet : held) {
            counts.merge(packet.message().getClass().getSimpleName(), 1, Integer::sum);
        }
        return counts.toString();
    }

    int drain(ChannelHandlerContext context, boolean prefix) {
        if (!context.executor().inEventLoop() || !context.channel().isActive() || !armed || held.isEmpty()) {
            throw new IllegalStateException("No active output hold to drain");
        }
        if (prefix && held.size() < 2) {
            throw new IllegalStateException("Partial drain needs at least two held packets");
        }
        int count = prefix ? 1 : held.size();
        for (int index = 0; index < count; index++) {
            Held packet = held.removeFirst();
            context.write(packet.message(), packet.promise());
        }
        if (!prefix) {
            if (!held.isEmpty()) {
                throw new IllegalStateException("The held queue changed during drain");
            }
            armed = false;
        }
        context.flush();
        return count;
    }

    @Override
    public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
        if (!armed) {
            context.write(message, promise);
        } else if (held.size() < CAPACITY) {
            held.add(new Held(message, promise));
        } else {
            ReferenceCountUtil.release(message);
            if (!overflowed) {
                overflowed = true;
                logger.severe("M6_FIXTURE_FAILED output hold exhausted at " + held.size() + " packets " + packetMix());
            }
            promise.tryFailure(new IllegalStateException("Output hold exhausted"));
            context.close();
        }
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext context) {
        var closed = new ClosedChannelException();
        for (Held packet : held) {
            ReferenceCountUtil.release(packet.message());
            packet.promise().tryFailure(closed);
        }
        held.clear();
    }
}
