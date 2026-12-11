package com.caiostoduto.loginPhaseProxy.intercept;

import com.caiostoduto.loginPhaseProxy.Constants;
import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.api.util.GameProfile;
import com.velocitypowered.proxy.connection.MinecraftConnection;
import com.velocitypowered.proxy.connection.backend.VelocityServerConnection;
import com.velocitypowered.proxy.connection.client.ConnectedPlayer;
import com.velocitypowered.proxy.network.Connections;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import com.velocitypowered.proxy.protocol.StateRegistry;
import com.velocitypowered.natives.compression.JavaVelocityCompressor;
import com.velocitypowered.proxy.protocol.netty.MinecraftCompressDecoder;
import com.velocitypowered.proxy.protocol.netty.MinecraftCompressorAndLengthEncoder;
import com.velocitypowered.proxy.protocol.netty.MinecraftDecoder;
import com.velocitypowered.proxy.protocol.netty.MinecraftEncoder;
import com.velocitypowered.proxy.protocol.netty.MinecraftVarintLengthEncoder;
import com.velocitypowered.proxy.protocol.packet.DisconnectPacket;
import com.velocitypowered.proxy.protocol.packet.HeaderAndFooterPacket;
import com.velocitypowered.proxy.protocol.packet.LoginAcknowledgedPacket;
import com.velocitypowered.proxy.protocol.packet.LoginPluginMessagePacket;
import com.velocitypowered.proxy.protocol.packet.LoginPluginResponsePacket;
import com.velocitypowered.proxy.protocol.packet.PluginMessagePacket;
import com.velocitypowered.proxy.protocol.packet.ServerLoginPacket;
import com.velocitypowered.proxy.protocol.packet.ServerLoginSuccessPacket;
import com.velocitypowered.proxy.protocol.packet.SetCompressionPacket;
import com.velocitypowered.proxy.protocol.packet.chat.ComponentHolder;
import com.velocitypowered.proxy.protocol.packet.config.FinishedUpdatePacket;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.helpers.NOPLogger;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FrontendInterceptorTest {
    private static final ProtocolVersion VERSION = ProtocolVersion.MINECRAFT_1_21;
    private static final int THRESHOLD = 256;
    private static final byte[] QUERY = {1, 2, 3, 4};
    private static final byte[] ANSWER = {9, 8, 7};

    private final EmbeddedChannel channel = new EmbeddedChannel();
    private final MinecraftConnection connection = new MinecraftConnection(channel, null) {
        @Override
        public void setCompressionThreshold(int threshold) {
            if (threshold < 0) {
                super.setCompressionThreshold(threshold);
                return;
            }
            // Velocity's own version reads the compression level from the server, which this test has none of.
            channel.pipeline().remove(Connections.FRAME_ENCODER);
            channel.pipeline().addBefore(Connections.MINECRAFT_DECODER, Connections.COMPRESSION_DECODER, new MinecraftCompressDecoder(threshold, JavaVelocityCompressor.FACTORY.create(6), ProtocolUtils.Direction.SERVERBOUND));
            channel.pipeline().addBefore(Connections.MINECRAFT_ENCODER, Connections.COMPRESSION_ENCODER, new MinecraftCompressorAndLengthEncoder(threshold, JavaVelocityCompressor.FACTORY.create(6)));
        }
    };
    private final List<Object> velocityReads = new ArrayList<>();
    private final String username = UUID.randomUUID().toString().substring(0, 16);
    /** What Velocity or a plugin does on top of switching to CONFIG when it handles LoginAcknowledged. */
    private Runnable onAcknowledge = () -> {};

    @BeforeAll
    static void logger() {
        Constants.logger = NOPLogger.NOP_LOGGER;
    }

    FrontendInterceptorTest() {
        channel.pipeline().addLast(Connections.FRAME_ENCODER, MinecraftVarintLengthEncoder.INSTANCE);
        channel.pipeline().addLast(Connections.MINECRAFT_DECODER, new MinecraftDecoder(ProtocolUtils.Direction.SERVERBOUND));
        channel.pipeline().addLast(Connections.MINECRAFT_ENCODER, new MinecraftEncoder(ProtocolUtils.Direction.CLIENTBOUND));
        channel.pipeline().addLast("loginphaseproxy", new FrontendInterceptor());
        // Stands in for Velocity's session handlers, which switch to CONFIG on LoginAcknowledged.
        channel.pipeline().addLast("velocity", new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                velocityReads.add(msg);
                if (msg instanceof LoginAcknowledgedPacket) {
                    connection.setState(StateRegistry.CONFIG);
                    onAcknowledge.run();
                }
            }
        });
        channel.pipeline().addLast(Connections.HANDLER, connection);
        connection.setProtocolVersion(VERSION);
        connection.setState(StateRegistry.LOGIN);
    }

    @Test
    void deniedLoginSendsCompressionBeforeTheDisconnect() {
        channel.writeAndFlush(new SetCompressionPacket(THRESHOLD));
        channel.writeAndFlush(DisconnectPacket.create(Component.text("denied"), VERSION, StateRegistry.LOGIN));

        assertEquals(0x03, nextPacketId());
        assertEquals(0x00, nextPacketId());
    }

    @Test
    void relaysBackendQueriesUntilTheBackendLogsIn() {
        holdLoginSuccess();
        assertEquals(StateRegistry.CONFIG, connection.getState(), "Velocity keeps the state it set");

        channel.writeAndFlush(new LoginPluginMessagePacket(7, "automodpack:connect", Unpooled.buffer()));
        assertEquals(0x04, nextPacketId());

        ByteBuf response = Unpooled.buffer();
        ProtocolUtils.writeVarInt(response, 0x02);
        ProtocolUtils.writeVarInt(response, 7);
        response.writeBoolean(false);
        channel.writeInbound(response);
        assertEquals(List.of(), velocityReads, "a login packet never reaches Velocity's decoder");

        interceptor().backendLoginComplete();
        channel.runPendingTasks();
        assertEquals(0x02, nextPacketId());

        acknowledge();
    }

    @Test
    void packetsFromOtherPluginsWaitForTheBackendLogin() {
        holdLoginSuccess();
        interceptor().backendLinked();
        channel.runPendingTasks();

        HeaderAndFooterPacket header = new HeaderAndFooterPacket(new ComponentHolder(VERSION, Component.text("header")), new ComponentHolder(VERSION, Component.text("footer")));
        channel.writeAndFlush(header);
        channel.writeAndFlush(new PluginMessagePacket("example:hello", Unpooled.buffer()));
        channel.advanceTimeBy(FrontendLoginGate.UNLINKED_WAIT_MILLIS * 2, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();
        assertNull(channel.readOutbound());

        channel.writeAndFlush(new LoginPluginMessagePacket(7, "automodpack:connect", Unpooled.buffer()));
        assertEquals(0x04, nextPacketId());

        interceptor().backendLoginComplete();
        channel.runPendingTasks();
        assertEquals(0x02, nextPacketId());
        assertEquals(configId(new PluginMessagePacket()), nextPacketId());
        assertNull(channel.readOutbound(), "Velocity's own queue holds the play packet until PLAY");

        acknowledge();
        connection.setState(StateRegistry.PLAY);
        assertEquals(StateRegistry.PLAY.getProtocolRegistry(ProtocolUtils.Direction.CLIENTBOUND, VERSION).getPacketId(header), nextPacketId());
    }

    @Test
    void aPluginBlockingTheBackendLoginOnTheClientGetsItAfterTheWait() {
        holdLoginSuccess();

        channel.writeAndFlush(new PluginMessagePacket("example:hello", Unpooled.buffer()));
        assertNull(channel.readOutbound());

        channel.advanceTimeBy(FrontendLoginGate.UNLINKED_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();
        assertEquals(0x02, nextPacketId());
        assertEquals(configId(new PluginMessagePacket()), nextPacketId());

        acknowledge();
    }

    @Test
    void aPluginTakingTheClientIntoAWorldReleasesTheLoginSuccess() {
        holdLoginSuccess();

        channel.writeAndFlush(FinishedUpdatePacket.INSTANCE);
        assertEquals(0x02, nextPacketId());
        assertEquals(configId(FinishedUpdatePacket.INSTANCE), nextPacketId());

        acknowledge();
    }

    @Test
    void limboApiSuccessBytesGoOutWhileLimboApiFramesThePackets() {
        channel.pipeline().remove(Connections.FRAME_ENCODER);
        ByteBuf limboFramed = Unpooled.wrappedBuffer(new byte[] {0x01, 0x02});
        holdLoginSuccess(limboSuccess(), limboFramed);

        Object prepared = new Object();
        channel.writeAndFlush(prepared);
        assertSame(limboFramed, channel.readOutbound());
        assertSame(prepared, channel.readOutbound());

        acknowledge();
    }

    @Test
    void limboApiSuccessIsEncodedAgainOnceVelocityFramesPacketsAgain() {
        channel.pipeline().remove(Connections.FRAME_ENCODER);
        ByteBuf limboFramed = Unpooled.wrappedBuffer(new byte[] {0x01, 0x02});
        holdLoginSuccess(limboSuccess(), limboFramed);
        channel.pipeline().addBefore(Connections.MINECRAFT_DECODER, Connections.FRAME_ENCODER, MinecraftVarintLengthEncoder.INSTANCE);

        interceptor().backendLoginComplete();
        channel.runPendingTasks();
        assertEquals(0x02, nextPacketId());
        assertEquals(0, limboFramed.refCnt());

        acknowledge();
    }

    @Test
    void compressionVelocityStartsAtTheSyntheticAcknowledgementWaitsForTheClient() {
        // Velocity 4.3.2 starts compressing for 26.4 clients when it handles LoginAcknowledged.
        onAcknowledge = () -> connection.setCompressionThreshold(THRESHOLD);
        channel.writeAndFlush(new SetCompressionPacket(THRESHOLD));
        assertEquals(0x03, nextPacketId());
        holdLoginSuccess();
        assertInstanceOf(MinecraftCompressorAndLengthEncoder.class, channel.pipeline().get(Connections.COMPRESSION_ENCODER));

        relayUncompressedUntilTheClientAcknowledges();
    }

    @Test
    void compressionLimboApiStartsAtTheSyntheticAcknowledgementWaitsForTheClient() {
        // LimboAPI on 26.4: a decompressor and a placeholder encoder at the acknowledgement, its real encoder once the login goes on.
        onAcknowledge = () -> {
            channel.pipeline().addBefore(Connections.MINECRAFT_DECODER, Connections.COMPRESSION_DECODER, new MinecraftCompressDecoder(THRESHOLD, JavaVelocityCompressor.FACTORY.create(6), ProtocolUtils.Direction.SERVERBOUND));
            channel.pipeline().addFirst(Connections.COMPRESSION_ENCODER, new ChannelOutboundHandlerAdapter());
        };
        channel.writeAndFlush(new SetCompressionPacket(THRESHOLD));
        assertEquals(0x03, nextPacketId());
        channel.pipeline().remove(Connections.FRAME_ENCODER);
        ByteBuf limboFramed = Unpooled.wrappedBuffer(new byte[] {0x01, 0x02});
        holdLoginSuccess(limboSuccess(), limboFramed);
        channel.pipeline().remove(Connections.COMPRESSION_ENCODER);
        channel.pipeline().addBefore(Connections.MINECRAFT_ENCODER, Connections.COMPRESSION_ENCODER, new MinecraftCompressorAndLengthEncoder(THRESHOLD, JavaVelocityCompressor.FACTORY.create(6)));

        relayUncompressedUntilTheClientAcknowledges();
        assertEquals(0, limboFramed.refCnt());
    }

    private void relayUncompressedUntilTheClientAcknowledges() {
        channel.writeAndFlush(new LoginPluginMessagePacket(7, "automodpack:connect", Unpooled.buffer()));
        assertEquals(0x04, nextPacketId(false));
        ByteBuf response = Unpooled.buffer();
        ProtocolUtils.writeVarInt(response, 0x02);
        ProtocolUtils.writeVarInt(response, 7);
        response.writeBoolean(false);
        channel.writeInbound(response);
        assertEquals(List.of(), velocityReads);

        interceptor().backendLoginComplete();
        channel.runPendingTasks();
        assertEquals(0x02, nextPacketId(false));
        assertNull(channel.readOutbound());

        acknowledge();
    }

    @Test
    void aClientLeavingWhileTheSuccessIsHeldIsNoError() {
        List<Throwable> errors = new ArrayList<>();
        channel.pipeline().addFirst(new ChannelInboundHandlerAdapter() {
            @Override
            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                errors.add(cause);
            }
        });
        ServerLoginSuccessPacket success = new ServerLoginSuccessPacket();
        success.setUuid(UUID.randomUUID());
        success.setUsername(username);
        success.setProperties(List.of());
        channel.writeAndFlush(success, channel.voidPromise());

        channel.close();
        assertEquals(List.of(), errors);
    }

    @Test
    void relaysQueriesAndAnswersByteForByte() {
        holdLoginSuccess();
        Backend backend = new Backend();

        backend.query(7, "automodpack:connect", QUERY);
        ByteBuf frame = nextFrame(channel.pipeline().get(Connections.COMPRESSION_ENCODER) != null);
        try {
            assertEquals(0x04, ProtocolUtils.readVarInt(frame));
            assertEquals(7, ProtocolUtils.readVarInt(frame));
            assertEquals("automodpack:connect", ProtocolUtils.readString(frame));
            assertArrayEquals(QUERY, ByteBufUtil.getBytes(frame));
        } finally {
            frame.release();
        }

        channel.writeInbound(answer(7, ANSWER));
        LoginPluginResponsePacket answer = backend.answer();
        assertEquals(7, answer.getId());
        assertTrue(answer.isSuccess());
        assertArrayEquals(ANSWER, ByteBufUtil.getBytes(answer.content()));
        answer.release();
        assertEquals(List.of(), velocityReads);
        assertEquals(List.of(), backend.velocityReads);

        backend.loggedIn();
        assertEquals(0x02, nextPacketId());
        acknowledge();
    }

    @Test
    void aBackendLoginWithoutAHeldLoginPassesItsQueriesToVelocity() {
        holdLoginSuccess();
        new Backend().loggedIn();
        assertEquals(0x02, nextPacketId());
        acknowledge();

        // A server switch: Velocity answers from what it saved, since the client left its login phase.
        Backend next = new Backend();
        next.query(7, "automodpack:connect", QUERY);
        assertInstanceOf(LoginPluginMessagePacket.class, next.velocityReads.getFirst());
        assertNull(channel.readOutbound());

        next.loggedIn();
        assertNull(next.channel.pipeline().get(BackendInterceptor.class));
    }

    @Test
    void relaysQueriesBesideAmbassadorWhileItHoldsAForgeLogin() {
        // Ambassador's handler holds a Forge client's login success itself and keeps the connection in LOGIN.
        channel.pipeline().addBefore("loginphaseproxy", "ambassador-server-success-listener", new ChannelDuplexHandler());
        ServerLoginSuccessPacket success = new ServerLoginSuccessPacket();
        success.setUuid(UUID.randomUUID());
        success.setUsername(username);
        success.setProperties(List.of());
        channel.writeAndFlush(success);
        assertEquals(0x02, nextPacketId());
        channel.runPendingTasks();
        assertEquals(List.of(), velocityReads, "Velocity is told nothing; Ambassador drives the login");
        Backend backend = new Backend();

        backend.query(0, "fml:loginwrapper", QUERY);
        assertInstanceOf(LoginPluginMessagePacket.class, backend.velocityReads.getFirst(), "Ambassador's own queries go to Ambassador");
        assertNull(channel.readOutbound());

        backend.query(7, "automodpack:connect", QUERY);
        assertEquals(0x04, nextPacketId());
        channel.writeInbound(answer(7, ANSWER));
        LoginPluginResponsePacket answer = backend.answer();
        assertEquals(7, answer.getId());
        assertArrayEquals(ANSWER, ByteBufUtil.getBytes(answer.content()));
        answer.release();

        channel.writeInbound(answer(0, ANSWER));
        assertInstanceOf(LoginPluginResponsePacket.class, velocityReads.getFirst(), "answers to Ambassador's queries stay with Ambassador");
        ReferenceCountUtil.release(velocityReads.getFirst());

        backend.loggedIn();
        assertNull(channel.pipeline().get(FrontendInterceptor.class));
        assertNull(backend.channel.pipeline().get(BackendInterceptor.class));
    }

    private static ByteBuf answer(int id, byte[] data) {
        ByteBuf response = Unpooled.buffer();
        ProtocolUtils.writeVarInt(response, 0x02);
        ProtocolUtils.writeVarInt(response, id);
        response.writeBoolean(true);
        response.writeBytes(data);
        return response;
    }

    /** The player's login to a backend, on Velocity's backend pipeline with the player's connection associated. */
    private final class Backend {
        final EmbeddedChannel channel = new EmbeddedChannel();
        final List<Object> velocityReads = new ArrayList<>();

        Backend() {
            MinecraftConnection backendConnection = new MinecraftConnection(channel, null);
            backendConnection.setAssociation(new VelocityServerConnection(null, null, player(), null));
            channel.pipeline().addLast("loginphaseproxy", new BackendInterceptor());
            channel.pipeline().addLast("velocity", new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                    velocityReads.add(msg);
                }
            });
            channel.pipeline().addLast(Connections.HANDLER, backendConnection);
            channel.writeAndFlush(new ServerLoginPacket(username, (UUID) null));
            assertInstanceOf(ServerLoginPacket.class, channel.readOutbound());
            FrontendInterceptorTest.this.channel.runPendingTasks();
        }

        void query(int id, String channelName, byte[] data) {
            channel.writeInbound(new LoginPluginMessagePacket(id, channelName, Unpooled.wrappedBuffer(data)));
            FrontendInterceptorTest.this.channel.runPendingTasks();
        }

        LoginPluginResponsePacket answer() {
            channel.runPendingTasks();
            return assertInstanceOf(LoginPluginResponsePacket.class, channel.readOutbound());
        }

        void loggedIn() {
            ServerLoginSuccessPacket success = new ServerLoginSuccessPacket();
            success.setUuid(UUID.randomUUID());
            success.setUsername(username);
            success.setProperties(List.of());
            channel.writeInbound(success);
            channel.runPendingTasks();
            FrontendInterceptorTest.this.channel.runPendingTasks();
        }
    }

    private ConnectedPlayer player() {
        try {
            Constructor<ConnectedPlayer> constructor = ConnectedPlayer.class.getDeclaredConstructor(
                    com.velocitypowered.proxy.VelocityServer.class, GameProfile.class, MinecraftConnection.class,
                    java.net.InetSocketAddress.class, String.class, boolean.class,
                    com.velocitypowered.api.network.HandshakeIntent.class, com.velocitypowered.api.proxy.crypto.IdentifiedKey.class);
            constructor.setAccessible(true);
            return constructor.newInstance(null, new GameProfile(UUID.randomUUID(), username, List.of()), connection, null, null, true, null, null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static ServerLoginSuccessPacket limboSuccess() {
        // LimboAPI writes a marker subclass its own encoder drops, then the success it encoded itself.
        return new ServerLoginSuccessPacket() {};
    }

    private static int configId(com.velocitypowered.proxy.protocol.MinecraftPacket packet) {
        return StateRegistry.CONFIG.getProtocolRegistry(ProtocolUtils.Direction.CLIENTBOUND, VERSION).getPacketId(packet);
    }

    private void holdLoginSuccess() {
        holdLoginSuccess(new ServerLoginSuccessPacket(), null);
    }

    private void holdLoginSuccess(ServerLoginSuccessPacket success, ByteBuf encoded) {
        success.setUuid(UUID.randomUUID());
        success.setUsername(username);
        success.setProperties(List.of());
        channel.writeAndFlush(success);
        if (encoded != null) {
            channel.writeAndFlush(encoded);
        }
        assertNull(channel.readOutbound());

        channel.runPendingTasks();
        assertInstanceOf(LoginAcknowledgedPacket.class, velocityReads.getLast());
        velocityReads.clear();
    }

    private void acknowledge() {
        channel.writeInbound(Unpooled.wrappedBuffer(new byte[] {0x03}));
        assertEquals(List.of(), velocityReads);
        assertNull(channel.pipeline().get(FrontendInterceptor.class));
        assertNull(channel.pipeline().get(ClientLoginDecoder.class));
        assertEquals(StateRegistry.CONFIG, connection.getState());
    }

    private FrontendInterceptor interceptor() {
        FrontendInterceptor interceptor = channel.pipeline().get(FrontendInterceptor.class);
        assertNotNull(interceptor);
        return interceptor;
    }

    /** The packet id of the next frame, read past its length and, once compression is on, its data length. */
    private int nextPacketId() {
        return nextPacketId(channel.pipeline().get(Connections.COMPRESSION_ENCODER) != null);
    }

    private int nextPacketId(boolean compressed) {
        ByteBuf frame = nextFrame(compressed);
        try {
            return ProtocolUtils.readVarInt(frame);
        } finally {
            frame.release();
        }
    }

    /** The next frame, read past its length and, once compression is on, its data length. */
    private ByteBuf nextFrame(boolean compressed) {
        ByteBuf frame = channel.readOutbound();
        assertNotNull(frame);
        ProtocolUtils.readVarInt(frame);
        if (!frame.isReadable()) {
            // The length encoder writes the length and the packet as two buffers.
            frame.release();
            frame = channel.readOutbound();
            assertNotNull(frame);
        }
        if (compressed) {
            assertEquals(0, ProtocolUtils.readVarInt(frame));
        }
        return frame;
    }
}
