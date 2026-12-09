package com.maticcm.failguard.testing.nativeprobe;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayDeque;
import java.util.logging.Logger;

/** Bounded, event-loop-confined hold for the crash-before-release fixture. */
final class LiveOutputHold extends ChannelOutboundHandlerAdapter {
    private static final int CAPACITY = 1024;
    private record Held(Object message, ChannelPromise promise) { }

    private final ArrayDeque<Held> held = new ArrayDeque<>();
    private final Logger logger;
    private boolean armed;

    LiveOutputHold(Logger logger) {
        this.logger = logger;
    }

    void arm() {
        armed = true;
    }

    int size() {
        return held.size();
    }

    @Override
    public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
        if (!armed) {
            context.write(message, promise);
        } else if (held.size() < CAPACITY) {
            held.add(new Held(message, promise));
        } else {
            ReferenceCountUtil.release(message);
            logger.severe("M6_FIXTURE_FAILED output hold exhausted at " + held.size() + " packets");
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
