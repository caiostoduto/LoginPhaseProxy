package com.caiostoduto.loginPhaseProxy.intercept;

import com.caiostoduto.loginPhaseProxy.utils.ProxyLoginSession;
import com.velocitypowered.proxy.connection.MinecraftConnection;
import com.velocitypowered.proxy.connection.backend.VelocityServerConnection;
import com.velocitypowered.proxy.protocol.packet.*;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;

import java.nio.channels.ClosedChannelException;

import static com.caiostoduto.loginPhaseProxy.Constants.logger;
import static com.caiostoduto.loginPhaseProxy.protocol.LoginPluginOwnership.isAmbassadorOwned;
import static com.caiostoduto.loginPhaseProxy.protocol.LoginPluginOwnership.isVelocityModernForwarding;

public class BackendInterceptor extends ChannelDuplexHandler {

    private ProxyLoginSession session;
    private ChannelHandlerContext ctx;

    // -------------------------------------------------------------------------
    // Handler lifecycle
    // -------------------------------------------------------------------------

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        this.ctx = ctx;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        super.channelActive(ctx);
    }

    // -------------------------------------------------------------------------
    // [S -> V]  inbound (backend server → Velocity)
    // -------------------------------------------------------------------------

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        logger.debug("[B][S->V] {}", msg);

        switch (msg) {
            case LoginPluginMessagePacket packet -> {
                // Velocity modern player information forwarding
                if (isVelocityModernForwarding(packet)) {
                    logger.debug("[B][S->V][pass] LoginPluginMessage id={} channel={} owner=velocity",
                            packet.getId(), packet.getChannel());
                    break; // Continue packet in pipeline
                }

                // Forge handshake [1.13, 1.20.1] (let ambassador handle)
                if (isAmbassadorOwned(packet)) {
                    logger.debug("[B][S->V][pass] LoginPluginMessage id={} channel={} owner=ambassador",
                            packet.getId(), packet.getChannel());
                    break; // Continue packet in pipeline
                }

                FrontendInterceptor frontend = session == null ? null : session.frontendBridge;
                if (frontend == null || !frontend.acceptsLoginPluginMessages()) {
                    logger.debug("[B][S->V][pass] LoginPluginMessage id={} channel={} reason=client-not-in-login",
                            packet.getId(), packet.getChannel());
                    break; // Continue packet in pipeline
                }

                // Send to the player via the frontend bridge.
                session.trackLoginPluginMessage(packet);
                logger.debug("[B][S->F][relay] LoginPluginMessage id={} channel={}",
                        packet.getId(), packet.getChannel());
                frontend.writeLoginPluginMessage(packet);
                ReferenceCountUtil.release(msg); // Release the original
                return; // Drop packet
            }
            case ServerLoginSuccessPacket ignored -> {
                completeBackendLogin(ctx);
                break; // Continue packet in pipeline
            }
            default -> {}
        }

        super.channelRead(ctx, msg);
    }

    // -------------------------------------------------------------------------
    // [V -> S]  outbound (Velocity → backend server)
    // -------------------------------------------------------------------------

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        logger.debug("[B][V->S] {}", msg);

        switch (msg) {
            case ServerLoginPacket packet -> {
                // Velocity is sending the login handshake to the backend — link the session now
                linkProxyLoginSession(packet);
            }
            default -> {}
        }

        super.write(ctx, msg, promise);
    }

    // -------------------------------------------------------------------------
    // Public API used by FrontendInterceptor
    // -------------------------------------------------------------------------

    /**
     * Writes a packet directly to the backend channel.
     * Uses ctx.writeAndFlush so the full outbound pipeline (encryption, etc.) is applied.
     */
    public void writeLoginPluginResponse(LoginPluginResponsePacket packet) {
        logger.debug("[F->B][relay] LoginPluginResponse id={} success={}",
                packet.getId(), packet.isSuccess());

        if (ctx == null) {
            logger.warn("[B][F->S][fail] LoginPluginResponse id={} reason=no-backend-context",
                    packet.getId());
            return;
        }

        LoginPluginResponsePacket copiedPacket = new LoginPluginResponsePacket(
                packet.getId(),
                packet.isSuccess(),
                packet.content().copy()
        );

        ctx.executor().execute(() -> {
            if (!ctx.channel().isActive()) {
                logger.warn("[B][F->S][fail] LoginPluginResponse id={} reason=channel-inactive",
                        packet.getId());
                ReferenceCountUtil.release(copiedPacket);
                return;
            }

            ctx.pipeline().writeAndFlush(copiedPacket).addListener(future -> {
                if (!future.isSuccess()) {
                    logger.warn("[B][F->S][fail] LoginPluginResponse id={} reason=write-failed",
                            copiedPacket.getId(), future.cause());
                    ReferenceCountUtil.release(copiedPacket);
                }
            });
        });
    }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    /**
     * Continue the flow by flushing the buffer from FrontendInterceptor and removing this from the pipeline.
     */
    private void completeBackendLogin(ChannelHandlerContext ctx) {
        ProxyLoginSession currentSession = session;

        if (currentSession == null) {
            // A server switch, or a login no frontend held: nothing waits on this backend.
            logger.debug("[B][S->V][complete] backend login complete without a held frontend login");
        } else if (currentSession.frontendBridge == null) {
            logger.warn("[B][S->V][complete] backend login complete, but frontend session is missing; cannot flush");
        } else {
            if (currentSession.hasOutstandingLoginPluginMessageIds()) {
                logger.warn("[B][S->V][complete] backend login complete with unanswered LoginPluginMessage ids {}; flushing anyway",
                        currentSession.outstandingLoginPluginMessageIds());
            }
            currentSession.frontendBridge.backendLoginComplete();
        }

        ctx.executor().execute(() -> {
            if (ctx.pipeline().context(this) != null) {
                ctx.pipeline().remove(this);
            }
            ctx.flush();

            if (currentSession != null) {
                currentSession.unlink();
            }
        });
    }

    /**
     * Looks up the session created by FrontendInterceptor and links this backend to it.
     */
    private void linkProxyLoginSession(ServerLoginPacket loginPacket) {
        String username = ctx.pipeline().get(MinecraftConnection.class) instanceof MinecraftConnection connection
                && connection.getAssociation() instanceof VelocityServerConnection server
                ? server.getPlayer().getUsername()
                : loginPacket.getUsername();
        session = ProxyLoginSession.link(username, this);

        if (session == null) {
            logger.debug("[B][V->S][link] no frontend session for username={}; its login queries go to Velocity", username);
            return;
        }
        logger.debug("[B][V->S][link] linked backend session username={}", username);
        FrontendInterceptor frontend = session.frontendBridge;
        if (frontend != null) {
            frontend.backendLinked();
        }
    }
}
