package com.maticcm.failguard.testing.nativeprobe;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.resources.Identifier;

/** Replies to the fixture's reserved backend probe without producing gameplay state. */
final class RouteHeartbeatResponder extends ChannelInboundHandlerAdapter {
    private static final Identifier CHANNEL = Identifier.fromNamespaceAndPath("failguard", "fixture_route_alive");
    private final FixtureOutputControls output;

    RouteHeartbeatResponder(FixtureOutputControls output) {
        this.output = output;
    }

    @Override
    public void channelRead(ChannelHandlerContext context, Object message) {
        if (message instanceof ServerboundCustomPayloadPacket packet
                && packet.payload() instanceof DiscardedPayload probe && CHANNEL.equals(probe.id())) {
            if (probe.data().length == 16) {
                output.replyToProxyProbe(new ClientboundCustomPayloadPacket(probe));
            }
            return;
        }
        context.fireChannelRead(message);
    }
}
