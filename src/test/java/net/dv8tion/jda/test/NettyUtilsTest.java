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

package net.dv8tion.jda.test;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import net.dv8tion.jda.api.utils.Compression;
import net.dv8tion.jda.api.utils.SocketTransport;
import net.dv8tion.jda.internal.audio.AudioPacket;
import net.dv8tion.jda.internal.utils.NettyUtils;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class NettyUtilsTest {
    @Test
    void testSslAndTransportNames() {
        assertEquals("JDK", NettyUtils.getSslProviderName());
        assertNotNull(NettyUtils.getTransportName(null));
        assertEquals("NIO (standard Java)", NettyUtils.getTransportName(SocketTransport.NIO));
        assertEquals(NioSocketChannel.class, NettyUtils.getSocketChannelClass(SocketTransport.NIO));
        assertEquals(NioDatagramChannel.class, NettyUtils.getDatagramChannelClass(SocketTransport.NIO));
        assertNotNull(NettyUtils.getIoHandlerFactory(null));
        assertNotNull(NettyUtils.getIoHandlerFactory(SocketTransport.NIO));
        assertFalse(SocketTransport.NIO.isNative());
        assertTrue(SocketTransport.NIO.isAvailable());
        assertTrue(SocketTransport.EPOLL.isNative());
        assertTrue(SocketTransport.EPOLL.getPriority() > SocketTransport.KQUEUE.getPriority());
        assertTrue(SocketTransport.KQUEUE.getPriority() > SocketTransport.IO_URING.getPriority());
        assertTrue(SocketTransport.IO_URING.getPriority() > SocketTransport.NIO.getPriority());
        assertSame(SocketTransport.resolve(null), SocketTransport.resolve(null));
        if (SocketTransport.EPOLL.isAvailable()) {
            assertEquals(SocketTransport.EPOLL, SocketTransport.resolve(null));
            assertEquals("Epoll (Linux native)", NettyUtils.getTransportName(null));
            assertTrue(NettyUtils.getSocketChannelClass(null).getSimpleName().contains("Epoll"));
            assertTrue(NettyUtils.getDatagramChannelClass(null).getSimpleName().contains("Epoll"));
        } else {
            SocketTransport.IO_URING.isAvailable();
        }
    }

    @Test
    void testCompressionSupported() {
        assertTrue(Compression.NONE.isSupported());
        assertTrue(Compression.ZLIB.isSupported());
        // ZSTD is on classpath in test environment
        assertTrue(Compression.ZSTD.isSupported());
    }

    @Test
    void testDatagramChannelClass() {
        assertNotNull(NettyUtils.getDatagramChannelClass());
        assertNotNull(NettyUtils.getDatagramChannelClass(null));
        assertEquals(NioDatagramChannel.class, NettyUtils.getDatagramChannelClass(SocketTransport.NIO));
    }

    @Test
    void testAudioPacketFromByteBuf() {
        ByteBuf buf = Unpooled.buffer();
        buf.writeByte(0x80); // version 2
        buf.writeByte(0x78); // type
        buf.writeShort(1234); // seq
        buf.writeInt(5678); // timestamp
        buf.writeInt(9999); // ssrc
        buf.writeBytes(new byte[] {1, 2, 3, 4});

        AudioPacket packet = new AudioPacket(buf);
        assertEquals(1234, (int) packet.getSequence());
        assertEquals(5678, packet.getTimestamp());
        assertEquals(9999, packet.getSSRC());
        assertEquals(4, packet.getEncodedAudio().remaining());
    }
}
