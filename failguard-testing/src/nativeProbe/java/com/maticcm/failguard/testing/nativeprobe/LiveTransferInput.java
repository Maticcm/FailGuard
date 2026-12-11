package com.maticcm.failguard.testing.nativeprobe;

import com.maticcm.failguard.paper.EncodedOutputHold;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.ReferenceCountUtil;
import java.util.Objects;
import java.util.logging.Logger;
import net.minecraft.network.HashedStack;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.world.inventory.ContainerInput;

/** Allows one scoped click on the decoded connection and arms egress before admitting it. */
final class LiveTransferInput extends ChannelInboundHandlerAdapter {
    private record Click(int menu, int state, int slot) {
        boolean matches(ServerboundContainerClickPacket packet) {
            return packet.containerId() == menu && packet.stateId() == state && packet.slotNum() == slot
                    && packet.buttonNum() == 0 && packet.containerInput() == ContainerInput.QUICK_MOVE
                    && packet.changedSlots().isEmpty() && HashedStack.EMPTY.equals(packet.carriedItem());
        }
    }

    private final Logger logger;
    private final EncodedOutputHold output;
    private Click allowedClick;
    private boolean offered;
    private boolean rejectedClick;
    private boolean rejectedAfterAdmission;
    private int remainingOffers;

    LiveTransferInput(Logger logger, EncodedOutputHold output, boolean serialTransfers) {
        this.logger = logger;
        this.output = output;
        this.remainingOffers = serialTransfers ? 2 : 1;
    }

    // Called on the connection event loop using menu metadata detached from the simulation thread.
    void offerClick(int menu, int state, int slot) {
        if (output == null || remainingOffers == 0 || allowedClick != null || output.isArmed()) {
            throw new IllegalStateException("The connection cannot authorize another fixture click");
        }
        offered = true;
        remainingOffers--;
        rejectedClick = false;
        rejectedAfterAdmission = false;
        allowedClick = new Click(menu, state, slot);
    }

    @Override
    public void channelRead(ChannelHandlerContext context, Object message) {
        if (message instanceof ServerboundContainerClickPacket packet) {
            if (allowedClick != null && allowedClick.matches(packet)) {
                allowedClick = null;
                Objects.requireNonNull(output).arm();
                context.fireChannelRead(message);
                return;
            }
            if (offered && allowedClick == null) {
                if (!rejectedAfterAdmission) {
                    logger.info("M6_CLIENT_CLICK_REJECTED scope=consumed held="
                            + Objects.requireNonNull(output).isArmed());
                    rejectedAfterAdmission = true;
                }
            } else if (!rejectedClick) {
                String scope = allowedClick == null ? "closed" : "offered";
                logger.info("M6_CLIENT_CLICK_REJECTED scope=" + scope);
                rejectedClick = true;
            }
        } else if (message instanceof ServerboundKeepAlivePacket || message instanceof ServerboundPongPacket
                || message instanceof ServerboundAcceptTeleportationPacket
                || message instanceof ServerboundChunkBatchReceivedPacket || message instanceof ServerboundPlayerLoadedPacket) {
            // These packets maintain the connection or acknowledge server-originated state.
            context.fireChannelRead(message);
            return;
        }
        ReferenceCountUtil.release(message);
    }
}
