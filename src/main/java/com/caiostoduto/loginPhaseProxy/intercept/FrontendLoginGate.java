package com.caiostoduto.loginPhaseProxy.intercept;

import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.proxy.connection.MinecraftConnection;
import com.velocitypowered.proxy.network.Connections;
import com.velocitypowered.proxy.protocol.MinecraftPacket;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import com.velocitypowered.proxy.protocol.StateRegistry;
import com.velocitypowered.proxy.protocol.netty.MinecraftCompressorAndLengthEncoder;
import com.velocitypowered.proxy.protocol.packet.DisconnectPacket;
import com.velocitypowered.proxy.protocol.packet.JoinGamePacket;
import com.velocitypowered.proxy.protocol.packet.LoginAcknowledgedPacket;
import com.velocitypowered.proxy.protocol.packet.LoginPluginMessagePacket;
import com.velocitypowered.proxy.protocol.packet.ServerLoginSuccessPacket;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;

import java.nio.channels.ClosedChannelException;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static com.caiostoduto.loginPhaseProxy.Constants.logger;

// Velocity gets a synthetic LoginAcknowledged (from 1.20.2 it waits for one before the backend login); the gate reads and encodes login packets itself.
final class FrontendLoginGate {
    /** How long packets from other plugins wait for a backend login that has not started yet. */
    static final long UNLINKED_WAIT_MILLIS = 5000;

    private enum Phase {
        /** Velocity has not sent the login success yet; nothing is touched. */
        EARLY,
        /** The login success is held, backend login queries are relayed and other packets wait. */
        HOLDING,
        // Released; the client's own LoginAcknowledged, which Velocity must not see twice, has not arrived yet.
        RELEASING,
        DONE
    }

    private record PendingWrite(Object message, ChannelPromise promise) {}

    private final FrontendInterceptor owner;
    private final Queue<PendingWrite> waiting = new ArrayDeque<>();
    private ChannelHandlerContext ctx;
    private ServerLoginSuccessPacket loginSuccess;
    private ChannelPromise loginSuccessPromise;
    /** The login success a plugin that encodes packets itself (LimboAPI) wrote after its marker packet. */
    private ByteBuf encodedSuccess;
    private boolean takenOver;
    private boolean backendLinked;
    private int compressionThreshold = -1;
    // The client compresses only from its own LoginAcknowledged (26.4), Velocity from the synthetic one, so the gate frames login packets below any compressor.
    private boolean selfFramed;
    private ScheduledFuture<?> deadline;
    private volatile Phase phase = Phase.EARLY;

    FrontendLoginGate(FrontendInterceptor owner) {
        this.owner = owner;
    }

    void attach(ChannelHandlerContext ctx) {
        this.ctx = ctx;
    }

    boolean early() {
        return phase == Phase.EARLY;
    }

    // Safe from any thread.
    boolean holding() {
        return phase == Phase.HOLDING;
    }

    void compression(int threshold) {
        compressionThreshold = threshold;
    }

    void hold(ServerLoginSuccessPacket packet, ChannelPromise promise) {
        loginSuccess = packet;
        loginSuccessPromise = promise;
        phase = Phase.HOLDING;
        // Runs after whoever wrote the success finishes that login step.
        ctx.executor().execute(this::takeOver);
    }

    private void takeOver() {
        if (phase != Phase.HOLDING) {
            return;
        }
        ChannelPipeline pipeline = ctx.pipeline();
        if (pipeline.context(Connections.MINECRAFT_DECODER) == null) {
            release();
            return;
        }
        takenOver = true;
        selfFramed = modern() && compressionThreshold >= 0 && pipeline.get(Connections.COMPRESSION_DECODER) == null;
        ClientLoginDecoder decoder = new ClientLoginDecoder(owner, version());
        if (selfFramed && pipeline.get(Connections.FRAME_ENCODER) != null) {
            // Compression handlers go in front of Velocity's codecs, so this stays below them.
            pipeline.addBefore(Connections.FRAME_ENCODER, ClientLoginDecoder.NAME, decoder);
        } else {
            pipeline.addBefore(Connections.MINECRAFT_DECODER, ClientLoginDecoder.NAME, decoder);
        }
        if (modern()) {
            // Velocity waits for this before it connects to the backend.
            ctx.fireChannelRead(new LoginAcknowledgedPacket());
        }
        logger.debug("[F][gate] holding login success until the backend login completes");
    }

    /**
     * Handles an outbound message while the login success is held or released.
     *
     * @return true when the gate took the message
     */
    boolean write(Object msg, ChannelPromise promise) {
        switch (phase) {
            case HOLDING -> {
                if (msg instanceof LoginPluginMessagePacket packet) {
                    writeLogin(packet, promise);
                    return true;
                }
                if (msg instanceof DisconnectPacket packet) {
                    DisconnectPacket login = DisconnectPacket.create(packet.getReason().getComponent(), version(), StateRegistry.LOGIN);
                    ReferenceCountUtil.release(packet);
                    writeLogin(login, promise);
                    stop(new ClosedChannelException());
                    return true;
                }
                if (msg instanceof ByteBuf bytes && encodedSuccess == null && loginSuccess.getClass() != ServerLoginSuccessPacket.class) {
                    // LimboAPI writes its own success as a marker packet followed by the bytes it encoded itself.
                    encodedSuccess = bytes;
                    promise.trySuccess();
                    return true;
                }
                if (msg instanceof MinecraftPacket packet && !entersWorld(packet)) {
                    // A PostLoginEvent message, tab list header or plugin message waits for the client.
                    waiting.add(new PendingWrite(msg, promise));
                    if (!backendLinked && deadline == null) {
                        deadline = ctx.executor().schedule(this::giveUp, UNLINKED_WAIT_MILLIS, TimeUnit.MILLISECONDS);
                    }
                    return true;
                }
                // Something takes the client into a world (a limbo plugin) or writes bytes the gate cannot read.
                logger.debug("[F][gate] releasing login success early for {}", msg.getClass().getSimpleName());
                release();
                return write(msg, promise);
            }
            default -> {
                return false;
            }
        }
    }

    /** A backend login for this player started, so whatever waits is not blocking it. */
    void backendLinked() {
        backendLinked = true;
        cancelDeadline();
    }

    // Must run on the channel's event loop.
    void release() {
        if (phase != Phase.HOLDING) {
            return;
        }
        cancelDeadline();
        ServerLoginSuccessPacket success = loginSuccess;
        ChannelPromise promise = loginSuccessPromise;
        loginSuccess = null;
        loginSuccessPromise = null;
        if (encodedSuccess != null && !selfFramed && !framed()) {
            ctx.write(encodedSuccess, promise);
        } else {
            ReferenceCountUtil.release(encodedSuccess);
            writeLogin(success, promise);
        }
        encodedSuccess = null;
        PendingWrite pending;
        while ((pending = waiting.poll()) != null) {
            ctx.write(pending.message(), pending.promise());
        }
        ctx.flush();
        if (takenOver && modern()) {
            phase = Phase.RELEASING;
            return;
        }
        finish();
    }

    boolean acknowledged() {
        if (phase != Phase.RELEASING) {
            return false;
        }
        finish();
        return true;
    }

    void cleanup() {
        stop(new ClosedChannelException());
    }

    private void giveUp() {
        deadline = null;
        if (phase == Phase.HOLDING && !backendLinked) {
            logger.debug("[F][gate] no backend login started within {} ms; releasing login success", UNLINKED_WAIT_MILLIS);
            release();
        }
    }

    private void finish() {
        phase = Phase.DONE;
        removeDecoder();
        owner.removeSelf();
    }

    private void stop(Throwable cause) {
        phase = Phase.DONE;
        cancelDeadline();
        removeDecoder();
        if (loginSuccessPromise != null) {
            fail(loginSuccessPromise, cause);
            loginSuccessPromise = null;
        }
        loginSuccess = null;
        ReferenceCountUtil.release(encodedSuccess);
        encodedSuccess = null;
        PendingWrite pending;
        while ((pending = waiting.poll()) != null) {
            ReferenceCountUtil.release(pending.message());
            fail(pending.promise(), cause);
        }
    }

    private static void fail(ChannelPromise promise, Throwable cause) {
        // Like Netty on close: failing a void promise (Velocity writes with them) fires the cause down the pipeline as an error.
        if (!promise.isVoid()) {
            promise.tryFailure(cause);
        }
    }

    private void writeLogin(MinecraftPacket packet, ChannelPromise promise) {
        ProtocolVersion version = version();
        ByteBuf encoded = ctx.alloc().buffer();
        try {
            // A marker subclass of the success (LimboAPI's) is not registered under its own class.
            MinecraftPacket registered = packet instanceof ServerLoginSuccessPacket ? new ServerLoginSuccessPacket() : packet;
            ProtocolUtils.writeVarInt(encoded, StateRegistry.LOGIN
                    .getProtocolRegistry(ProtocolUtils.Direction.CLIENTBOUND, version).getPacketId(registered));
            packet.encode(encoded, ProtocolUtils.Direction.CLIENTBOUND, version);
        } catch (RuntimeException e) {
            encoded.release();
            promise.tryFailure(e);
            return;
        } finally {
            ReferenceCountUtil.release(packet);
        }
        ChannelHandlerContext below = selfFramed ? ctx.pipeline().context(ClientLoginDecoder.NAME) : null;
        if (below == null) {
            ctx.write(encoded, promise);
            return;
        }
        ByteBuf frame = ctx.alloc().buffer(encoded.readableBytes() + 5);
        ProtocolUtils.writeVarInt(frame, encoded.readableBytes());
        frame.writeBytes(encoded);
        encoded.release();
        below.write(frame, promise);
    }

    /** JoinGame, or a packet only the configuration phase has: someone is setting the client up for a world. */
    private boolean entersWorld(MinecraftPacket packet) {
        if (packet instanceof JoinGamePacket) {
            return true;
        }
        return modern()
                && StateRegistry.CONFIG.getProtocolRegistry(ProtocolUtils.Direction.CLIENTBOUND, version()).containsPacket(packet)
                && !StateRegistry.PLAY.getProtocolRegistry(ProtocolUtils.Direction.CLIENTBOUND, version()).containsPacket(packet);
    }

    /** Whether the pipeline frames what is written, or a plugin that encodes packets itself took framing over. */
    private boolean framed() {
        return ctx.pipeline().get(Connections.FRAME_ENCODER) != null || compressing();
    }

    private boolean compressing() {
        return ctx.pipeline().get(Connections.COMPRESSION_ENCODER) instanceof MinecraftCompressorAndLengthEncoder;
    }

    private void removeDecoder() {
        if (ctx != null && ctx.pipeline().get(ClientLoginDecoder.NAME) != null) {
            ctx.pipeline().remove(ClientLoginDecoder.NAME);
        }
    }

    private void cancelDeadline() {
        if (deadline != null) {
            deadline.cancel(false);
            deadline = null;
        }
    }

    private boolean modern() {
        return version().noLessThan(ProtocolVersion.MINECRAFT_1_20_2);
    }

    private ProtocolVersion version() {
        return connection().getProtocolVersion();
    }

    private MinecraftConnection connection() {
        return ctx.pipeline().get(MinecraftConnection.class);
    }
}
