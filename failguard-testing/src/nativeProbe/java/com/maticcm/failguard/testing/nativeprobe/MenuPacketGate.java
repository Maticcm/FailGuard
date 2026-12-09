package com.maticcm.failguard.testing.nativeprobe;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;
import java.util.ArrayDeque;
import java.util.List;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;

/** One-shot gate for the fixture's embedded channel and one native slot update batch. */
final class MenuPacketGate extends ChannelOutboundHandlerAdapter {
    private static final int CAPACITY = 16;

    private record Held(ClientboundContainerSetSlotPacket packet, ChannelPromise promise) {
    }

    private final ArrayDeque<Held> held = new ArrayDeque<>();
    private boolean armed;
    private String rejectedPacket;

    void arm() {
        armed = true;
    }

    @Override
    public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
        if (!armed) {
            context.write(message, promise);
            return;
        }
        if (rejectedPacket != null || !(message instanceof ClientboundContainerSetSlotPacket slot) || held.size() == CAPACITY) {
            if (rejectedPacket == null) {
                rejectedPacket = message.getClass().getSimpleName();
            }
            ReferenceCountUtil.release(message);
            promise.tryFailure(new IllegalStateException("Unsupported or oversized fixture packet batch"));
            discard();
            return;
        }
        held.addLast(new Held(slot, promise));
    }

    String rejectedPacket() {
        return rejectedPacket;
    }

    List<ClientboundContainerSetSlotPacket> trace() {
        if (rejectedPacket != null) {
            throw new IllegalStateException("Fixture packet gate failed closed");
        }
        return held.stream().map(Held::packet).toList();
    }

    void release(ChannelHandlerContext context, long receivedEpoch, long expectedEpoch) {
        if (rejectedPacket != null || receivedEpoch != expectedEpoch) {
            discard();
            throw new IllegalStateException("Invalid fixture durability receipt");
        }
        armed = false;
        while (!held.isEmpty()) {
            Held next = held.removeFirst();
            context.write(next.packet(), next.promise());
        }
        context.flush();
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext context) {
        discard();
    }

    private void discard() {
        while (!held.isEmpty()) {
            Held next = held.removeFirst();
            ReferenceCountUtil.release(next.packet());
            next.promise().tryFailure(new IllegalStateException("Fixture packet gate discarded"));
        }
    }
}
