package com.maticcm.failguard.paper;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/** Replies on the authenticated proxy's play connection without touching simulation state. */
final class PaperRouteHeartbeat extends ChannelInboundHandlerAdapter {
    private static final String COMMON = "net.minecraft.network.protocol.common.";
    private static final String CHANNEL = "failguard:route_alive";
    private final EncodedOutputHold output;
    private final Class<?> serverbound;
    private final Class<?> discarded;
    private final Method payload;
    private final Method identifier;
    private final Method data;
    private final Constructor<?> clientbound;
    private final Object channelId;

    PaperRouteHeartbeat(ClassLoader loader, EncodedOutputHold output) throws ReflectiveOperationException {
        this.output = output;
        serverbound = Class.forName(COMMON + "ServerboundCustomPayloadPacket", false, loader);
        discarded = Class.forName(COMMON + "custom.DiscardedPayload", false, loader);
        var payloadType = Class.forName(COMMON + "custom.CustomPacketPayload", false, loader);
        var identifierType = Class.forName("net.minecraft.resources.Identifier", false, loader);
        payload = serverbound.getMethod("payload");
        identifier = discarded.getMethod("id");
        data = discarded.getMethod("data");
        clientbound = Class.forName(COMMON + "ClientboundCustomPayloadPacket", false, loader)
                .getConstructor(payloadType);
        if (payload.getReturnType() != payloadType || identifier.getReturnType() != identifierType
                || data.getReturnType() != byte[].class) {
            throw new NoSuchMethodException("Unexpected pinned Paper payload binding");
        }
        channelId = identifierType.getMethod("parse", String.class).invoke(null, CHANNEL);
    }

    @Override
    public void channelRead(ChannelHandlerContext context, Object message) throws ReflectiveOperationException {
        if (message.getClass() == serverbound) {
            var value = payload.invoke(message);
            if (value.getClass() == discarded && channelId.equals(identifier.invoke(value))) {
                if (((byte[]) data.invoke(value)).length == 16 && output.isUsable()) {
                    output.writeRouteHeartbeat(clientbound.newInstance(value));
                }
                return;
            }
        }
        context.fireChannelRead(message);
    }
}
