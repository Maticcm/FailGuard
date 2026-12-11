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
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundRecipeBookAddPacket;
import net.minecraft.network.protocol.game.ClientboundSetCursorItemPacket;
import net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket;
import net.minecraft.network.protocol.game.ClientboundSetPlayerInventoryPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAdvancementsPacket;

/** Allows only this fixture's two control packets to bypass the installed output hold. */
final class FixtureOutputControls extends ChannelOutboundHandlerAdapter {
    private final Channel channel;
    private final EncodedOutputHold hold;
    private ChannelPromise control;
    private int firstEffect;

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

    ChannelOutboundHandlerAdapter tracePrefix() {
        return new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
                boolean candidate = firstEffect == 0 && hold.isArmed() && isGameplayEffect(message);
                int before = hold.size();
                context.write(message, promise);
                if (candidate && hold.size() == before + 1) {
                    firstEffect = before + 1;
                }
            }
        };
    }

    int firstEffectPrefix() {
        if (firstEffect < 2 || firstEffect >= hold.size()) {
            throw new IllegalStateException("Expected ambient traffic before the first held gameplay effect");
        }
        return firstEffect;
    }

    private static boolean isGameplayEffect(Object packet) {
        return packet instanceof ClientboundContainerSetContentPacket
                || packet instanceof ClientboundContainerSetSlotPacket
                || packet instanceof ClientboundRecipeBookAddPacket
                || packet instanceof ClientboundSetCursorItemPacket
                || packet instanceof ClientboundSetHeldSlotPacket
                || packet instanceof ClientboundSetPlayerInventoryPacket
                || packet instanceof ClientboundSystemChatPacket
                || packet instanceof ClientboundUpdateAdvancementsPacket;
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
