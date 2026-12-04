/*
 * Copyright 2015 Austin Keener, Michael Ritter, Florian Spieß, and the JDA contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.dv8tion.jda.test.audio;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.socket.DatagramChannel;
import net.dv8tion.jda.api.audio.AudioModuleConfig;
import net.dv8tion.jda.api.audio.AudioReceiveHandler;
import net.dv8tion.jda.api.audio.AudioSendHandler;
import net.dv8tion.jda.api.audio.OpusPacket;
import net.dv8tion.jda.api.audio.dave.DaveProtocolCallbacks;
import net.dv8tion.jda.api.audio.dave.PassthroughDaveSessionFactory;
import net.dv8tion.jda.api.audio.factory.IAudioSendFactory;
import net.dv8tion.jda.api.audio.factory.IAudioSendSystem;
import net.dv8tion.jda.api.audio.factory.IPacketProvider;
import net.dv8tion.jda.api.audio.hooks.ListenerProxy;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.SelfUser;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.audio.AudioConnection;
import net.dv8tion.jda.internal.audio.AudioEncryption;
import net.dv8tion.jda.internal.audio.AudioPacket;
import net.dv8tion.jda.internal.audio.CryptoAdapter;
import net.dv8tion.jda.internal.audio.DaveCryptoAdapter;
import net.dv8tion.jda.internal.managers.AudioManagerImpl;
import net.dv8tion.jda.internal.utils.ResizingByteBuf;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AudioConnectionTest {
    private static AudioConnection createConnection(
            JDAImpl jda, Guild guild, IAudioSendFactory sendFactory, boolean ready) throws Exception {
        SelfUser selfUser = mock(SelfUser.class);
        when(selfUser.getIdLong()).thenReturn(222L);
        when(jda.getIdentifierString()).thenReturn("JDA-Test");
        when(jda.getAudioModuleConfig()).thenReturn(new AudioModuleConfig());
        when(jda.getSelfUser()).thenReturn(selfUser);
        when(jda.getAudioSendFactory()).thenReturn(sendFactory);

        VoiceChannel channel = mock(VoiceChannel.class);
        when(channel.getJDA()).thenReturn(jda);
        when(channel.getGuild()).thenReturn(guild);
        when(channel.getId()).thenReturn("111");
        when(channel.getIdLong()).thenReturn(111L);

        AudioManagerImpl manager = mock(AudioManagerImpl.class);
        when(manager.getJDA()).thenReturn(jda);
        when(manager.getListenerProxy()).thenReturn(new ListenerProxy());
        when(manager.isAutoReconnect()).thenReturn(false);

        AudioConnection conn = new AudioConnection(manager, "wss://example.discord.media", "sess", "tok", channel);
        Object ws = conn.getWebSocket();
        byte[] key = new byte[32];
        ThreadLocalRandom.current().nextBytes(key);
        setField(ws, "secretKey", key);
        setField(ws, "ssrc", 4242);
        setField(
                ws,
                "crypto",
                new DaveCryptoAdapter(
                        CryptoAdapter.getAdapter(AudioEncryption.AEAD_XCHACHA20_POLY1305_RTPSIZE, key),
                        new PassthroughDaveSessionFactory()
                                .createDaveSession(mock(DaveProtocolCallbacks.class), 222L, 111L),
                        4242));
        if (ready) {
            setField(ws, "ready", true);
        }
        return conn;
    }

    @Test
    void packetProviderGetNextPacketByteBufIsIndependentFromNextFrameAndShutdownSafe() throws Exception {
        JDAImpl jda = mock(JDAImpl.class);
        Guild guild = mock(Guild.class);
        AtomicReference<IPacketProvider> providerRef = new AtomicReference<>();
        AtomicBoolean stopped = new AtomicBoolean(false);
        IAudioSendSystem sendSystem = new IAudioSendSystem() {
            @Override
            public void start() {}

            @Override
            public void shutdown() {
                stopped.set(true);
            }
        };
        IAudioSendFactory factory = provider -> {
            providerRef.set(provider);
            return sendSystem;
        };

        AudioConnection conn = createConnection(jda, guild, factory, true);
        DatagramChannel datagramChannel = mock(DatagramChannel.class);
        when(datagramChannel.isActive()).thenReturn(true);
        when(datagramChannel.alloc()).thenReturn(PooledByteBufAllocator.DEFAULT);
        when(datagramChannel.close()).thenReturn(mock(ChannelFuture.class));
        setField(conn, "udpChannel", datagramChannel);

        AtomicReference<ByteBuffer> frameRef =
                new AtomicReference<>(ByteBuffer.wrap("frame-one".getBytes(StandardCharsets.UTF_8)));
        conn.setSendingHandler(new AudioSendHandler() {
            @Override
            public boolean canProvide() {
                return true;
            }

            @Override
            public ByteBuffer provide20MsAudio() {
                return frameRef.get().duplicate();
            }

            @Override
            public boolean isOpus() {
                return true;
            }
        });

        IPacketProvider provider = providerRef.get();
        assertThat(provider).isNotNull();
        assertThatThrownBy(provider::getUdpSocket).isInstanceOf(UnsupportedOperationException.class);

        ByteBuf pkt1 = provider.getNextPacketByteBuf(true);
        assertThat(pkt1).isNotNull();
        byte[] snap1 = new byte[pkt1.readableBytes()];
        pkt1.getBytes(pkt1.readerIndex(), snap1);

        frameRef.set(ByteBuffer.wrap("frame-two-longer".getBytes(StandardCharsets.UTF_8)));
        ByteBuf pkt2 = provider.getNextPacketByteBuf(true);
        assertThat(pkt2).isNotNull();
        try {
            byte[] afterSecondCall = new byte[pkt1.readableBytes()];
            pkt1.getBytes(pkt1.readerIndex(), afterSecondCall);
            assertThat(afterSecondCall).containsExactly(snap1);
            assertThat(pkt2).isNotEqualTo(pkt1);
        } finally {
            pkt1.release();
            pkt2.release();
        }

        conn.shutdown();
        assertThat(stopped.get()).isTrue();
        verify(datagramChannel).close();
        assertThat(provider.getNextPacketByteBuf(true)).isNull();
    }

    @Test
    void handleReceivedPacketDispatchesEncodedAudioAndCleansUpOnRemoveUserSsrc() throws Exception {
        JDAImpl jda = mock(JDAImpl.class);
        Guild guild = mock(Guild.class);
        AudioConnection conn = createConnection(jda, guild, p -> mock(IAudioSendSystem.class), false);

        List<OpusPacket> received = new ArrayList<>();
        conn.setReceivingHandler(new AudioReceiveHandler() {
            @Override
            public boolean canReceiveEncoded() {
                return true;
            }

            @Override
            public void handleEncodedAudio(OpusPacket packet) {
                received.add(packet);
            }
        });

        Object ws = conn.getWebSocket();
        CryptoAdapter crypto = (CryptoAdapter) getField(ws, "crypto");
        ResizingByteBuf encrypted = new ResizingByteBuf(256);
        ByteBuf wrongSsrc = Unpooled.buffer(64);
        try {
            int remoteSsrc = 9876;
            long remoteUserId = 555666777L;

            AudioPacket.writeEncryptedPacket(
                    (char) 7,
                    4800,
                    remoteSsrc,
                    ByteBuffer.wrap("opus-data".getBytes(StandardCharsets.UTF_8)),
                    crypto,
                    encrypted);

            // Unknown SSRC must be ignored
            conn.handleReceivedPacket(encrypted.buffer().duplicate());
            assertThat(received).isEmpty();

            // Register SSRC -> handle packet -> verify encoded dispatch
            invoke(conn, "updateUserSSRC", new Class<?>[] {int.class, long.class}, remoteSsrc, remoteUserId);
            conn.handleReceivedPacket(encrypted.buffer().duplicate());
            assertThat(received).hasSize(1);
            assertThat(received.get(0).getUserId()).isEqualTo(remoteUserId);
            assertThat(received.get(0).getOpusAudio()).isEqualTo("opus-data".getBytes(StandardCharsets.UTF_8));

            // Remove user SSRC -> subsequent packets ignored again
            invoke(conn, "removeUserSSRC", new Class<?>[] {long.class}, remoteUserId);
            conn.handleReceivedPacket(encrypted.buffer().duplicate());
            assertThat(received).hasSize(1);

            // Tiny packet (<12 bytes) is safely ignored
            wrongSsrc.writeBytes(new byte[] {1, 2, 3});
            conn.handleReceivedPacket(wrongSsrc);
        } finally {
            encrypted.release();
            wrongSsrc.release();
            conn.shutdown();
            crypto.release();
        }
    }

    @Test
    void testAudioWebSocketDoesNotDoubleClose() throws Exception {
        JDAImpl jda = mock(JDAImpl.class);
        Guild guild = mock(Guild.class);
        when(jda.getClient()).thenReturn(mock(net.dv8tion.jda.internal.requests.WebSocketClient.class));
        when(jda.getDirectAudioController())
                .thenReturn(mock(net.dv8tion.jda.internal.managers.DirectAudioControllerImpl.class));
        AudioConnection conn = createConnection(jda, guild, p -> mock(IAudioSendSystem.class), false);
        Object ws = conn.getWebSocket();
        assertThat(ws).isNotNull();

        net.dv8tion.jda.internal.managers.AudioManagerImpl manager =
                mock(net.dv8tion.jda.internal.managers.AudioManagerImpl.class);
        setField(manager, "CONNECTION_LOCK", new java.util.concurrent.locks.ReentrantLock());
        when(guild.getAudioManager()).thenReturn(manager);

        invoke(
                ws,
                "close",
                new Class<?>[] {net.dv8tion.jda.api.audio.hooks.ConnectionStatus.class},
                net.dv8tion.jda.api.audio.hooks.ConnectionStatus.NOT_CONNECTED);
        // Second close must be an idempotent no-op without double-releasing crypto or failing
        invoke(
                ws,
                "close",
                new Class<?>[] {net.dv8tion.jda.api.audio.hooks.ConnectionStatus.class},
                net.dv8tion.jda.api.audio.hooks.ConnectionStatus.NOT_CONNECTED);

        assertThat(getField(ws, "crypto")).isNull();
        assertThat((Boolean) getField(ws, "shutdown")).isTrue();
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void invoke(Object target, String name, Class<?>[] paramTypes, Object... args) throws Exception {
        Method m = target.getClass().getDeclaredMethod(name, paramTypes);
        m.setAccessible(true);
        m.invoke(target, args);
    }
}
