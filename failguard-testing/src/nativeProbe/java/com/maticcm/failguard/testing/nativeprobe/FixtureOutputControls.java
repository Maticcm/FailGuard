package com.maticcm.failguard.testing.nativeprobe;

import com.maticcm.failguard.paper.EncodedOutputHold;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import java.util.Objects;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;

/** Allows only this fixture's two control packets to bypass the installed output hold. */
final class FixtureOutputControls extends ChannelOutboundHandlerAdapter {
    private final Channel channel;
    private final EncodedOutputHold hold;
    private ChannelPromise control;

    FixtureOutputControls(Channel channel, EncodedOutputHold hold) {
        this.channel = channel;
        this.hold = hold;
    }

    void replyToProxyProbe(ClientboundCustomPayloadPacket response) {
        writeControl(response);
        channel.flush();
    }

    void writeReleaseWitness(long sequence) {
        var message = Component.literal("FAILGUARD_RELEASE_WITNESS_" + sequence);
        writeControl(new ClientboundSystemChatPacket(message, false));
    }

    private void writeControl(Packet<?> packet) {
        if (!hold.isUsable() || control != null) {
            throw new IllegalStateException("Fixture control has no qualified output path");
        }
        var promise = channel.newPromise();
        control = promise;
        try {
            channel.write(packet, promise);
            if (control != null || (promise.isDone() && !promise.isSuccess())) {
                throw new IllegalStateException("Fixture control did not reach the pinned encoder", promise.cause());
            }
        } finally {
            control = null;
        }
    }

    @Override
    public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
        if (promise == control && message instanceof ByteBuf encoded && encoded.isReadable() && hold.isUsable()) {
            control = null;
            Objects.requireNonNull(context.pipeline().context(hold)).write(message, promise);
            return;
        }
        context.write(message, promise);
    }
}
