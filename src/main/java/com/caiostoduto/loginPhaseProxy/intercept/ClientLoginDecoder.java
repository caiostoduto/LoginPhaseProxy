package com.caiostoduto.loginPhaseProxy.intercept;

import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.proxy.protocol.MinecraftPacket;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import com.velocitypowered.proxy.protocol.StateRegistry;
import com.velocitypowered.proxy.protocol.packet.LoginAcknowledgedPacket;
import com.velocitypowered.proxy.protocol.packet.LoginPluginResponsePacket;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.ReferenceCountUtil;

import static com.caiostoduto.loginPhaseProxy.Constants.logger;

// Reads the client's login packets in front of Velocity's decoder, so Velocity's state never changes.
final class ClientLoginDecoder extends ChannelInboundHandlerAdapter {
    static final String NAME = "loginphaseproxy-client-login";

    private final FrontendInterceptor owner;
    private final ProtocolVersion version;
    private final StateRegistry.PacketRegistry.ProtocolRegistry registry;

    ClientLoginDecoder(FrontendInterceptor owner, ProtocolVersion version) {
        this.owner = owner;
        this.version = version;
        this.registry = StateRegistry.LOGIN.getProtocolRegistry(ProtocolUtils.Direction.SERVERBOUND, version);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (!(msg instanceof ByteBuf frame)) {
            ctx.fireChannelRead(msg);
            return;
        }
        int start = frame.readerIndex();
        MinecraftPacket packet;
        try {
            packet = registry.createPacket(ProtocolUtils.readVarInt(frame));
        } catch (RuntimeException e) {
            packet = null;
        }
        if (packet instanceof LoginAcknowledgedPacket && !owner.clientAcknowledged()) {
            frame.readerIndex(start);
            ctx.fireChannelRead(frame);
            return;
        }
        try {
            if (packet instanceof LoginPluginResponsePacket response) {
                response.decode(frame, ProtocolUtils.Direction.SERVERBOUND, version);
                owner.clientLoginPluginResponse(response);
            } else if (!(packet instanceof LoginAcknowledgedPacket)) {
                logger.debug("[F][C->V][drop] {} while the client is in its login phase",
                        packet == null ? "unknown packet" : packet.getClass().getSimpleName());
            }
        } finally {
            ReferenceCountUtil.release(packet);
            frame.release();
        }
    }
}
