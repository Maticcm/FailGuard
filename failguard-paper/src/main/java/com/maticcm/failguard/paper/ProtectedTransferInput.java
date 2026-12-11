package com.maticcm.failguard.paper;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.ReferenceCountUtil;
import java.util.logging.Level;
import java.util.logging.Logger;

/** One outstanding quick-move offer on the decoded connection. */
public final class ProtectedTransferInput extends ChannelInboundHandlerAdapter {
    private record Click(int menu, int state, int slot) { }

    private final Logger logger;
    private final Channel channel;
    private final ChannelHandler decoder;
    private final PaperTransferPackets packets;
    private final EncodedOutputHold output;
    private Click allowedClick;
    private boolean offered;
    private boolean rejectedClick;
    private boolean rejectedAfterAdmission;
    private int rejectedWhileOffered;

    ProtectedTransferInput(Logger logger, Channel channel, ChannelHandler decoder, PaperTransferPackets packets,
                           EncodedOutputHold output) {
        this.logger = logger;
        this.channel = channel;
        this.decoder = decoder;
        this.packets = packets;
        this.output = output;
    }

    /** Called on the event loop with menu metadata detached from the simulation thread. */
    public void offerClick(int menu, int state, int slot) {
        if (!channel.eventLoop().inEventLoop() || !channel.isActive() || !hasPlayDecoder() || output == null
                || !output.isUsable() || allowedClick != null || output.isArmed()) {
            throw new IllegalStateException("The connection cannot authorize a protected click");
        }
        offered = true;
        rejectedClick = false;
        rejectedAfterAdmission = false;
        rejectedWhileOffered = 0;
        allowedClick = new Click(menu, state, slot);
    }

    @Override
    public void channelRead(ChannelHandlerContext context, Object message) {
        boolean accepted;
        try {
            if (!hasPlayDecoder()) {
                throw new IllegalStateException("The connection no longer has the pinned play decoder");
            }
            accepted = accepts(message);
        } catch (Throwable failure) {
            ReferenceCountUtil.release(message);
            context.close();
            if (failure instanceof Error error) {
                throw error;
            }
            logger.log(Level.SEVERE, "M6_FIXTURE_FAILED protected packet admission", failure);
            return;
        }
        if (accepted) {
            context.fireChannelRead(message);
        } else {
            ReferenceCountUtil.release(message);
        }
    }

    private boolean accepts(Object packet) throws Throwable {
        if (!packets.isClick(packet)) {
            return packets.isAcknowledgement(packet);
        }
        var click = allowedClick;
        if (click != null && packets.matches(packet, click.menu(), click.state(), click.slot())) {
            allowedClick = null;
            output.arm();
            logger.info("M6_CLIENT_CLICK_ADMITTED rejectedWhileOffered=" + rejectedWhileOffered);
            return true;
        }
        if (click != null && rejectedWhileOffered < Integer.MAX_VALUE) {
            rejectedWhileOffered++;
        }
        if (offered && click == null) {
            if (!rejectedAfterAdmission) {
                logger.info("M6_CLIENT_CLICK_REJECTED scope=consumed held=" + output.isArmed());
                rejectedAfterAdmission = true;
            }
        } else if (!rejectedClick) {
            logger.info("M6_CLIENT_CLICK_REJECTED scope=" + (click == null ? "closed" : "offered"));
            rejectedClick = true;
        }
        return false;
    }

    private boolean hasPlayDecoder() {
        return channel.pipeline().get("decoder") == decoder;
    }
}
