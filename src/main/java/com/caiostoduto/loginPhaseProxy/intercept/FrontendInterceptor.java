package com.caiostoduto.loginPhaseProxy.intercept;

import com.caiostoduto.loginPhaseProxy.utils.ProxyLoginSession;
import com.velocitypowered.proxy.protocol.packet.LoginPluginMessagePacket;
import com.velocitypowered.proxy.protocol.packet.LoginPluginResponsePacket;
import com.velocitypowered.proxy.protocol.packet.ServerLoginSuccessPacket;
import com.velocitypowered.proxy.protocol.packet.SetCompressionPacket;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;
import org.adde0109.ambassador.forge.ForgeConstants;

import java.nio.channels.ClosedChannelException;

import static com.caiostoduto.loginPhaseProxy.Constants.logger;

public class FrontendInterceptor extends ChannelDuplexHandler {

    private final FrontendLoginGate loginGate = new FrontendLoginGate(this);

    private ProxyLoginSession session;
    private ChannelHandlerContext ctx;

    // -------------------------------------------------------------------------
    // Handler lifecycle
    // -------------------------------------------------------------------------

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        this.ctx = ctx;
        loginGate.attach(ctx);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        cleanup();
        super.channelInactive(ctx);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
        cleanup();
        super.handlerRemoved(ctx);
    }

    // -------------------------------------------------------------------------
    // [V -> C]  outbound (Velocity → client)
    // -------------------------------------------------------------------------

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        logger.debug("[F][V->C] {}", msg);

        if (msg instanceof SetCompressionPacket packet) {
            loginGate.compression(packet.getThreshold());
        }
        if (msg instanceof ServerLoginSuccessPacket packet && loginGate.early()) {
            if (isAmbassadorLoginOwner(ctx)) {
                logger.debug("[F][V->C][pass] ServerLoginSuccessPacket uuid={} owner=ambassador", packet.getUuid());
            } else {
                openSession(packet);
                logger.debug("[F][V->C][hold] ServerLoginSuccessPacket uuid={}", packet.getUuid());
                loginGate.hold(packet, promise);
                return;
            }
        } else if (loginGate.write(msg, promise)) {
            return;
        }

        super.write(ctx, msg, promise);
    }

    // -------------------------------------------------------------------------
    // [C -> V]  the client's login packets, read by ClientLoginDecoder
    // -------------------------------------------------------------------------

    /**
     * @return true when the client's LoginAcknowledged was consumed because Velocity already got one
     */
    boolean clientAcknowledged() {
        return loginGate.acknowledged();
    }

    /** Relays the client's answer to a backend login query. */
    void clientLoginPluginResponse(LoginPluginResponsePacket packet) {
        ProxyLoginSession current = session;
        BackendInterceptor backend = current == null ? null : current.backendBridge;
        if (backend == null || !current.isBackendLinked() || !current.consumeLoginPluginResponse(packet)) {
            logger.debug("[F][C->V][drop] LoginPluginResponse id={} reason=untracked", packet.getId());
            return;
        }
        logger.debug("[F][C->B][relay] LoginPluginResponse id={} success={}", packet.getId(), packet.isSuccess());
        backend.writeLoginPluginResponse(packet);
    }

    // -------------------------------------------------------------------------
    // Public API used by BackendInterceptor
    // -------------------------------------------------------------------------

    /**
     * True while backend login queries can still reach the client. Safe from any thread.
     */
    public boolean acceptsLoginPluginMessages() {
        return loginGate.holding();
    }

    /**
     * Tells the gate a backend login for this player started.
     */
    public void backendLinked() {
        if (ctx != null) {
            ctx.executor().execute(loginGate::backendLinked);
        }
    }

    /**
     * Sends the held login success to the client now that the backend finished its login.
     */
    public void backendLoginComplete() {
        if (ctx != null) {
            ctx.executor().execute(loginGate::release);
        }
    }

    /**
     * Relays a backend login query to the client. If the client already left its login phase, the
     * backend gets a "not understood" answer instead.
     */
    public void writeLoginPluginMessage(LoginPluginMessagePacket packet) {
        logger.debug("[B->F][relay] LoginPluginMessage id={} channel={}", packet.getId(), packet.getChannel());

        if (ctx == null) {
            logger.warn("[F][B->C][fail] LoginPluginMessage id={} channel={} reason=no-frontend-context",
                    packet.getId(), packet.getChannel());
            return;
        }

        LoginPluginMessagePacket copiedPacket = new LoginPluginMessagePacket(
                packet.getId(),
                packet.getChannel(),
                packet.content().copy()
        );

        ctx.executor().execute(() -> {
            if (!ctx.channel().isActive()) {
                logger.warn("[F][B->C][fail] LoginPluginMessage id={} channel={} reason=channel-inactive",
                        copiedPacket.getId(), copiedPacket.getChannel(), new ClosedChannelException());
                ReferenceCountUtil.release(copiedPacket);
                return;
            }

            if (!loginGate.holding()) {
                refuse(copiedPacket);
                return;
            }

            ctx.pipeline().writeAndFlush(copiedPacket).addListener(future -> {
                if (!future.isSuccess()) {
                    logger.warn("[F][B->C][fail] LoginPluginMessage id={} channel={} reason=write-failed",
                            copiedPacket.getId(), copiedPacket.getChannel(), future.cause());
                }
            });
        });
    }

    void removeSelf() {
        if (ctx != null && ctx.pipeline().context(this) != null) {
            ctx.pipeline().remove(this);
        }
    }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    /**
     * Cleans up session state and releases any buffered packets. Safe to call more than once.
     */
    private void cleanup() {
        if (session != null) {
            session.close();
            session = null;
        }

        loginGate.cleanup();
    }

    /**
     * Registers this login in ProxyLoginSession so the BackendInterceptor of the player's backend login finds it.
     */
    private void openSession(ServerLoginSuccessPacket packet) {
        session = ProxyLoginSession.open(packet.getUsername(), this);
        logger.debug("[F][session] opened frontend session username={}", packet.getUsername());
    }

    private void refuse(LoginPluginMessagePacket packet) {
        logger.debug("[F][B->C][refuse] LoginPluginMessage id={} channel={} reason=client-left-login",
                packet.getId(), packet.getChannel());
        ProxyLoginSession current = session;
        BackendInterceptor backend = current == null ? null : current.backendBridge;
        if (backend != null && current.consumeLoginPluginMessageId(packet.getId())) {
            backend.writeLoginPluginResponse(new LoginPluginResponsePacket(packet.getId(), false, Unpooled.EMPTY_BUFFER));
        }
        ReferenceCountUtil.release(packet);
    }

    private boolean isAmbassadorLoginOwner(ChannelHandlerContext ctx) {
        return ctx.pipeline().context(ForgeConstants.SERVER_SUCCESS_LISTENER) != null;
    }
}
