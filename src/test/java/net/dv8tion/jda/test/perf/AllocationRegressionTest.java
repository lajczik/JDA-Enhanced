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

package net.dv8tion.jda.test.perf;

import com.github.luben.zstd.Zstd;
import com.sun.management.ThreadMXBean;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.DatagramPacket;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocket08FrameDecoder;
import io.netty.handler.codec.http.websocketx.WebSocket08FrameEncoder;
import io.netty.util.concurrent.FastThreadLocal;
import io.netty.util.concurrent.FastThreadLocalThread;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.audio.SpeakingMode;
import net.dv8tion.jda.api.audit.ThreadLocalReason;
import net.dv8tion.jda.api.components.ResolvedMedia;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.events.GenericEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.session.ShutdownEvent;
import net.dv8tion.jda.api.hooks.InterfacedEventManager;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.utils.MarkdownSanitizer;
import net.dv8tion.jda.api.utils.MediaType;
import net.dv8tion.jda.api.utils.NettyConfig;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import net.dv8tion.jda.internal.audio.AudioPacket;
import net.dv8tion.jda.internal.audio.CryptoAdapter;
import net.dv8tion.jda.internal.entities.UserImpl;
import net.dv8tion.jda.internal.requests.CallbackContext;
import net.dv8tion.jda.internal.utils.ClassWalker;
import net.dv8tion.jda.internal.utils.ResizingByteBuf;
import net.dv8tion.jda.internal.utils.cache.ChannelCacheViewImpl;
import net.dv8tion.jda.internal.utils.compress.ZlibStreamDecoder;
import net.dv8tion.jda.internal.utils.compress.ZstdStreamDecoder;
import net.dv8tion.jda.internal.utils.json.BuiltinJsonEngine;
import net.dv8tion.jda.internal.utils.requestbody.MultipartBody;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.netty.http.client.HttpClient;

import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.Deflater;

import static org.assertj.core.api.Assertions.assertThat;

class AllocationRegressionTest {
    private static final String SAMPLE_MSG_JSON = "{\"t\":\"MESSAGE_CREATE\",\"s\":1042,\"op\":0,\"d\":{"
            + "\"id\":\"1234567890123456789\",\"channel_id\":\"987654321098765432\",\"guild_id\":\"111222333444555666\","
            + "\"content\":\"Hello world! Checking performance of gateway JSON parsing and dispatch in JDA-Enhanced.\","
            + "\"timestamp\":\"2026-11-28T18:00:00.000000+00:00\",\"tts\":false,\"mention_everyone\":false,"
            + "\"mentions\":[],\"mention_roles\":[],\"attachments\":[],\"embeds\":[],\"flags\":0,"
            + "\"author\":{\"id\":\"222333444555666777\",\"username\":\"lajczi\",\"discriminator\":\"0\",\"avatar\":\"a_1234567890abcdef\",\"bot\":false},"
            + "\"member\":{\"roles\":[\"333444555666777888\",\"444555666777888999\"],\"joined_at\":\"2024-01-01T00:00:00.000000+00:00\",\"deaf\":false,\"mute\":false}"
            + "}}";

    private static volatile Object blackhole;
    private static volatile long blackholeLong;

    private static double measureBytesPerOp(int warmup, int iters, Runnable task) {
        java.lang.management.ThreadMXBean raw = ManagementFactory.getThreadMXBean();
        Assumptions.assumeTrue(raw instanceof ThreadMXBean);
        ThreadMXBean mx = (ThreadMXBean) raw;
        Assumptions.assumeTrue(mx.isThreadAllocatedMemorySupported());
        if (!mx.isThreadAllocatedMemoryEnabled()) {
            mx.setThreadAllocatedMemoryEnabled(true);
        }
        int effectiveWarmup = Math.max(warmup, 6000);
        for (int i = 0; i < effectiveWarmup; i++) {
            task.run();
        }
        long tid = Thread.currentThread().threadId();
        double minBytesPerOp = Double.POSITIVE_INFINITY;
        for (int round = 0; round < 3; round++) {
            long before = mx.getThreadAllocatedBytes(tid);
            for (int i = 0; i < iters; i++) {
                task.run();
            }
            long after = mx.getThreadAllocatedBytes(tid);
            double sample = (double) (after - before) / iters;
            if (sample < minBytesPerOp) {
                minBytesPerOp = sample;
            }
        }
        return minBytesPerOp;
    }

    private static double measureTotalBytesPerOpOnVirtualThread(int warmup, int iters, Runnable task) {
        java.lang.management.ThreadMXBean raw = ManagementFactory.getThreadMXBean();
        Assumptions.assumeTrue(raw instanceof ThreadMXBean);
        ThreadMXBean mx = (ThreadMXBean) raw;
        Assumptions.assumeTrue(mx.isThreadAllocatedMemorySupported());
        if (!mx.isThreadAllocatedMemoryEnabled()) {
            mx.setThreadAllocatedMemoryEnabled(true);
        }
        double[] result = new double[] {Double.POSITIVE_INFINITY};
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        Thread.ofVirtual().name("jda-alloc-vt").start(() -> {
            try {
                int effectiveWarmup = Math.max(warmup, 6000);
                for (int i = 0; i < effectiveWarmup; i++) {
                    task.run();
                }
                double minBytesPerOp = Double.POSITIVE_INFINITY;
                for (int round = 0; round < 3; round++) {
                    long before = mx.getTotalThreadAllocatedBytes();
                    for (int i = 0; i < iters; i++) {
                        task.run();
                    }
                    long after = mx.getTotalThreadAllocatedBytes();
                    double sample = (double) (after - before) / iters;
                    if (sample < minBytesPerOp) {
                        minBytesPerOp = sample;
                    }
                }
                result[0] = minBytesPerOp;
            } catch (Throwable t) {
                error.set(t);
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
        if (error.get() != null) {
            throw new RuntimeException(error.get());
        }
        return result[0];
    }

    private static void logMetric(String label, double bytesPerOp, double limit) {
        System.out.printf("[ALLOC] %-42s = %9.1f B/op (limit %.1f)%n", label, bytesPerOp, limit);
    }

    private static void runOnFastThreadLocalThread(String name, Runnable task) {
        java.util.concurrent.atomic.AtomicReference<Throwable> error =
                new java.util.concurrent.atomic.AtomicReference<>();
        FastThreadLocalThread thread = new FastThreadLocalThread(
                () -> {
                    try {
                        task.run();
                    } catch (Throwable t) {
                        error.set(t);
                    } finally {
                        FastThreadLocal.removeAll();
                    }
                },
                name);
        thread.start();
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted waiting for FastThreadLocalThread " + name, e);
        }
        Throwable failure = error.get();
        if (failure instanceof RuntimeException re) {
            throw re;
        }
        if (failure instanceof Error err) {
            throw err;
        }
        if (failure != null) {
            throw new RuntimeException(failure);
        }
    }

    @Test
    void verifyAllocationBudgets() {
        BuiltinJsonEngine fastJson = new BuiltinJsonEngine();
        byte[] jsonBytes = SAMPLE_MSG_JSON.getBytes(StandardCharsets.UTF_8);
        ByteBuf directBuf = Unpooled.directBuffer(jsonBytes.length).writeBytes(jsonBytes);
        ByteBuf outBuf = Unpooled.directBuffer(2048);
        DataObject sampleObj = DataObject.fromJson(SAMPLE_MSG_JSON, false);

        try {
            double fastReadBytes = measureBytesPerOp(3000, 10000, () -> {
                directBuf.readerIndex(0);
                blackhole = fastJson.fromJsonMap(directBuf);
            });
            logMetric("BuiltinJsonEngine.fromJsonMap(ByteBuf)", fastReadBytes, 3_100.0);
            assertThat(fastReadBytes)
                    .as("BuiltinJsonEngine.fromJsonMap(ByteBuf) B/op")
                    .isLessThanOrEqualTo(3_100.0);

            double vtReadBytes = measureTotalBytesPerOpOnVirtualThread(3000, 10000, () -> {
                directBuf.readerIndex(0);
                blackhole = fastJson.fromJsonMap(directBuf);
            });
            logMetric("VT BuiltinJsonEngine.fromJsonMap", vtReadBytes, 3_600.0);
            assertThat(vtReadBytes).as("VT BuiltinJsonEngine.fromJsonMap B/op").isLessThanOrEqualTo(3_600.0);

            double fastWriteBytes = measureBytesPerOp(3000, 10000, () -> {
                outBuf.clear();
                fastJson.writeJson(outBuf, sampleObj.toMap());
            });
            logMetric("BuiltinJsonEngine.writeJson(ByteBuf)", fastWriteBytes, 1_500.0);
            assertThat(fastWriteBytes)
                    .as("BuiltinJsonEngine.writeJson(ByteBuf) B/op")
                    .isLessThanOrEqualTo(1_500.0);
        } finally {
            directBuf.release();
            outBuf.release();
        }

        double cacheViewBytes = measureBytesPerOp(3000, 10000, () -> {
            blackhole = new ChannelCacheViewImpl<>(GuildChannel.class);
        });
        logMetric("new ChannelCacheViewImpl<>(Guild)", cacheViewBytes, 450.0);
        assertThat(cacheViewBytes).as("new ChannelCacheViewImpl<>(Guild) B/op").isLessThanOrEqualTo(450.0);

        ChannelCacheViewImpl<GuildChannel> channelCache = new ChannelCacheViewImpl<>(GuildChannel.class);
        double ofTypeBytes = measureBytesPerOp(10000, 20000, () -> {
            blackhole = channelCache.ofType(TextChannel.class).getElementById(123456789L);
        });
        logMetric("ChannelCacheView.ofType(Text).getById", ofTypeBytes, 24.0);
        assertThat(ofTypeBytes).as("ChannelCacheView.ofType(Text).getById B/op").isLessThanOrEqualTo(24.0);

        double createMsgBytes = measureBytesPerOp(3000, 10000, () -> {
            try (MessageCreateData data =
                    new MessageCreateBuilder().setContent("Short reply").build()) {
                blackhole = data;
            }
        });
        logMetric("MessageCreateBuilder short build()", createMsgBytes, 800.0);
        assertThat(createMsgBytes).as("MessageCreateBuilder short build() B/op").isLessThanOrEqualTo(800.0);

        double embedBytes = measureBytesPerOp(3000, 10000, () -> {
            blackhole = new EmbedBuilder()
                    .setTitle("Hi", "https://discord.com")
                    .setDescription("Some embed text")
                    .addField("k", "v", true)
                    .build();
        });
        logMetric("EmbedBuilder small build()", embedBytes, 600.0);
        assertThat(embedBytes).as("EmbedBuilder small build() B/op").isLessThanOrEqualTo(600.0);

        double plainSanitizeBytes = measureBytesPerOp(5000, 20000, () -> {
            blackhole = MarkdownSanitizer.sanitize("Hello world from JDA-Enhanced benchmark run!");
        });
        logMetric("MarkdownSanitizer.sanitize(plain)", plainSanitizeBytes, 256.0);
        assertThat(plainSanitizeBytes)
                .as("MarkdownSanitizer.sanitize(plain) B/op")
                .isLessThanOrEqualTo(256.0);

        double quoteSanitizeBytes = measureBytesPerOp(5000, 20000, () -> {
            blackhole = MarkdownSanitizer.sanitize("> **bold** _italic_\n> second `line` test");
        });
        logMetric("MarkdownSanitizer.sanitize(quotes)", quoteSanitizeBytes, 650.0);
        assertThat(quoteSanitizeBytes)
                .as("MarkdownSanitizer.sanitize(quotes) B/op")
                .isLessThanOrEqualTo(650.0);

        double mediaTypeBytes = measureBytesPerOp(5000, 20000, () -> {
            blackhole = MediaType.parse("application/json; charset=utf-8");
        });
        logMetric("MediaType.parse", mediaTypeBytes, 8.0);
        assertThat(mediaTypeBytes).as("MediaType.parse B/op").isLessThanOrEqualTo(8.0);

        ByteBufAllocator unpooled = UnpooledByteBufAllocator.DEFAULT;
        double multipartBytes = measureBytesPerOp(3000, 10000, () -> {
            try (MultipartBody body = new MultipartBody.Builder()
                    .addFormDataPart("payload_json", SAMPLE_MSG_JSON)
                    .build()) {
                ByteBuf b = body.getByteBuf(unpooled);
                blackhole = b;
                b.release();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        logMetric("MultipartBody single-part getByteBuf", multipartBytes, 2_200.0);
        assertThat(multipartBytes)
                .as("MultipartBody single-part getByteBuf B/op")
                .isLessThanOrEqualTo(2_200.0);

        byte[] key = new byte[32];
        CryptoAdapter xchacha = new CryptoAdapter.XChaCha20Poly1305Adapter(key);
        ByteBuffer opusFrame = ByteBuffer.allocateDirect(160);
        ResizingByteBuf pktOut = new ResizingByteBuf(512);
        try {
            double xchaBytes = measureBytesPerOp(10000, 10000, () -> {
                opusFrame.position(0).limit(160);
                new AudioPacket((char) 1, 960, 42, opusFrame).asEncryptedPacket(xchacha, pktOut);
            });
            logMetric("AudioPacket + XChaCha20 encrypt", xchaBytes, 1_850.0);
            assertThat(xchaBytes).as("AudioPacket + XChaCha20 encrypt B/op").isLessThanOrEqualTo(1_850.0);
        } finally {
            pktOut.release();
        }

        // Netty WebSocket & Compression gates
        byte[] zstdCompressed = Zstd.compress(jsonBytes);
        EmbeddedChannel zstdChannel = new EmbeddedChannel(new ZstdStreamDecoder());
        try {
            double zstdBytes = measureBytesPerOp(3000, 5000, () -> {
                ByteBuf in = PooledByteBufAllocator.DEFAULT
                        .directBuffer(zstdCompressed.length)
                        .writeBytes(zstdCompressed);
                zstdChannel.writeInbound(new BinaryWebSocketFrame(in));
                ByteBuf out = zstdChannel.readInbound();
                blackhole = DataObject.fromJson(out, true);
                out.release();
            });
            logMetric("ZstdStreamDecoder -> DataObject.fromJson", zstdBytes, 2_700.0);
            assertThat(zstdBytes)
                    .as("ZstdStreamDecoder -> DataObject.fromJson B/op")
                    .isLessThanOrEqualTo(2_700.0);
        } finally {
            zstdChannel.finishAndReleaseAll();
        }

        byte[] sampleEtf = sampleObj.toETF();
        byte[] zstdEtfCompressed = Zstd.compress(sampleEtf);
        EmbeddedChannel zstdEtfChannel = new EmbeddedChannel(new ZstdStreamDecoder());
        try {
            double zstdEtfBytes = measureBytesPerOp(3000, 5000, () -> {
                ByteBuf in = PooledByteBufAllocator.DEFAULT
                        .directBuffer(zstdEtfCompressed.length)
                        .writeBytes(zstdEtfCompressed);
                zstdEtfChannel.writeInbound(new BinaryWebSocketFrame(in));
                ByteBuf out = zstdEtfChannel.readInbound();
                blackhole = DataObject.fromETF(out, false, true);
                out.release();
            });
            logMetric("ZstdStreamDecoder -> DataObject.fromETF", zstdEtfBytes, 2_900.0);
            assertThat(zstdEtfBytes)
                    .as("ZstdStreamDecoder -> DataObject.fromETF B/op")
                    .isLessThanOrEqualTo(2_900.0);
        } finally {
            zstdEtfChannel.finishAndReleaseAll();
        }

        final int zlibCount = 24000;
        byte[][] zlibPackets = new byte[zlibCount][];
        Deflater deflater = new Deflater();
        byte[] deflateScratch = new byte[jsonBytes.length + 64];
        try {
            for (int i = 0; i < zlibCount; i++) {
                deflater.setInput(jsonBytes);
                int n = deflater.deflate(deflateScratch, 0, deflateScratch.length, Deflater.SYNC_FLUSH);
                zlibPackets[i] = java.util.Arrays.copyOf(deflateScratch, n);
            }
        } finally {
            deflater.end();
        }
        EmbeddedChannel zlibChannel = new EmbeddedChannel(new ZlibStreamDecoder());
        final int[] zIdx = {0};
        try {
            double zlibBytes = measureBytesPerOp(6000, 5000, () -> {
                byte[] pkt = zlibPackets[zIdx[0]++];
                ByteBuf in =
                        PooledByteBufAllocator.DEFAULT.directBuffer(pkt.length).writeBytes(pkt);
                zlibChannel.writeInbound(new BinaryWebSocketFrame(in));
                ByteBuf out = zlibChannel.readInbound();
                blackhole = DataObject.fromJson(out, true);
                out.release();
            });
            logMetric("ZlibStreamDecoder -> DataObject.fromJson", zlibBytes, 4_800.0);
            assertThat(zlibBytes)
                    .as("ZlibStreamDecoder -> DataObject.fromJson B/op")
                    .isLessThanOrEqualTo(4_800.0);
        } finally {
            zlibChannel.finishAndReleaseAll();
        }

        runOnFastThreadLocalThread("jda-alloc-ws-udp", () -> {
            EmbeddedChannel wsOut = new EmbeddedChannel(new WebSocket08FrameEncoder(true));
            wsOut.config().setAllocator(NettyConfig.DEFAULT_ALLOCATOR);
            try {
                double wsWriteBytes = measureBytesPerOp(3000, 10000, () -> {
                    ByteBuf payload = wsOut.alloc().buffer(32);
                    payload.writeBytes(jsonBytes, 0, 24);
                    wsOut.writeAndFlush(new TextWebSocketFrame(payload), wsOut.voidPromise());
                    ByteBuf wire = wsOut.readOutbound();
                    blackhole = wire;
                    wire.release();
                });
                logMetric("WS writeAndFlush (voidPromise)", wsWriteBytes, 290.0);
                assertThat(wsWriteBytes)
                        .as("WS writeAndFlush (voidPromise) B/op")
                        .isLessThanOrEqualTo(290.0);
            } finally {
                wsOut.finishAndReleaseAll();
            }

            EmbeddedChannel udpOut = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
            udpOut.config().setAllocator(NettyConfig.DEFAULT_ALLOCATOR);
            InetSocketAddress udpTarget = new InetSocketAddress(InetAddress.getLoopbackAddress(), 50000);
            try {
                double udpWriteBytes = measureBytesPerOp(3000, 10000, () -> {
                    ByteBuf payload = udpOut.alloc().directBuffer(120);
                    payload.writeZero(120);
                    udpOut.writeAndFlush(new DatagramPacket(payload, udpTarget), udpOut.voidPromise());
                    DatagramPacket pkt = udpOut.readOutbound();
                    blackhole = pkt;
                    pkt.release();
                });
                logMetric("Audio Datagram writeAndFlush(voidPromise)", udpWriteBytes, 160.0);
                assertThat(udpWriteBytes)
                        .as("Audio Datagram writeAndFlush(voidPromise) B/op")
                        .isLessThanOrEqualTo(160.0);
            } finally {
                udpOut.finishAndReleaseAll();
            }
        });

        HttpClient preconfiguredClient = HttpClient.create()
                .baseUrl("https://discord.com/api/v10")
                .headers(h -> h.set(HttpHeaderNames.USER_AGENT, "JDA-Bench"));
        double reactorChainBytes = measureBytesPerOp(3000, 10000, () -> {
            blackhole = preconfiguredClient.get().uri("/channels/1/messages").responseSingle((r, m) -> m);
        });
        logMetric("Reactor HttpClient preconfigured chain", reactorChainBytes, 590.0);
        assertThat(reactorChainBytes)
                .as("Reactor HttpClient preconfigured chain B/op")
                .isLessThanOrEqualTo(590.0);

        // Keep WebSocket08FrameDecoder referenced in perf suite
        EmbeddedChannel wsDec = new EmbeddedChannel(new WebSocket08FrameDecoder(false, false, 65536));
        wsDec.finishAndReleaseAll();

        double classWalkerBytes = measureBytesPerOp(6000, 20000, () -> {
            blackhole = ClassWalker.getHierarchy(MessageReceivedEvent.class, GenericEvent.class);
        });
        logMetric("ClassWalker.getHierarchy(hit)", classWalkerBytes, 8.0);
        assertThat(classWalkerBytes).as("ClassWalker.getHierarchy(hit) B/op").isLessThanOrEqualTo(8.0);

        double permSetBytes = measureBytesPerOp(6000, 20000, () -> {
            blackhole = Permission.getPermissions(0x41FL);
        });
        logMetric("Permission.getPermissions(long)", permSetBytes, 48.0);
        assertThat(permSetBytes).as("Permission.getPermissions(long) B/op").isLessThanOrEqualTo(48.0);

        java.util.EnumSet<Permission> permEnumSet =
                java.util.EnumSet.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND);
        double permRawBytes = measureBytesPerOp(6000, 20000, () -> {
            blackholeLong = Permission.getRaw(permEnumSet);
        });
        logMetric("Permission.getRaw(EnumSet)", permRawBytes, 40.0);
        assertThat(permRawBytes).as("Permission.getRaw(EnumSet) B/op").isLessThanOrEqualTo(40.0);

        java.util.List<Permission> permList = java.util.List.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND);
        double permListRawBytes = measureBytesPerOp(6000, 20000, () -> {
            blackholeLong = Permission.getRaw(permList);
        });
        logMetric("Permission.getRaw(List)", permListRawBytes, 8.0);
        assertThat(permListRawBytes).as("Permission.getRaw(List) B/op").isLessThanOrEqualTo(8.0);

        double smallDataObjBytes = measureBytesPerOp(6000, 20000, () -> {
            blackhole = DataObject.empty(4).put("op", 1).put("d", 42L);
        });
        logMetric("DataObject.empty(4) small payload", smallDataObjBytes, 224.0);
        assertThat(smallDataObjBytes)
                .as("DataObject.empty(4) small payload B/op")
                .isLessThanOrEqualTo(224.0);

        double cbContextReadBytes = measureBytesPerOp(6000, 20000, () -> {
            blackhole = CallbackContext.isCallbackContext();
        });
        logMetric("CallbackContext.isCallbackContext()", cbContextReadBytes, 8.0);
        assertThat(cbContextReadBytes)
                .as("CallbackContext.isCallbackContext() B/op")
                .isLessThanOrEqualTo(8.0);

        double msgFlagBytes = measureBytesPerOp(6000, 20000, () -> {
            blackhole = Message.MessageFlag.fromBitField(64);
        });
        logMetric("MessageFlag.fromBitField(64)", msgFlagBytes, 48.0);
        assertThat(msgFlagBytes).as("MessageFlag.fromBitField(64) B/op").isLessThanOrEqualTo(48.0);

        double embedFlagBytes = measureBytesPerOp(6000, 20000, () -> {
            blackhole = MessageEmbed.MessageEmbedFlag.fromBitField(32);
        });
        logMetric("MessageEmbedFlag.fromBitField(32)", embedFlagBytes, 48.0);
        assertThat(embedFlagBytes).as("MessageEmbedFlag.fromBitField(32) B/op").isLessThanOrEqualTo(48.0);

        double mediaFlagBytes = measureBytesPerOp(6000, 20000, () -> {
            blackhole = ResolvedMedia.ResolvedMediaFlag.fromBitField(1);
        });
        logMetric("ResolvedMediaFlag.fromBitField(1)", mediaFlagBytes, 48.0);
        assertThat(mediaFlagBytes).as("ResolvedMediaFlag.fromBitField(1) B/op").isLessThanOrEqualTo(48.0);

        double speakingModesBytes = measureBytesPerOp(6000, 20000, () -> {
            blackhole = SpeakingMode.getModes(1);
        });
        logMetric("SpeakingMode.getModes(1)", speakingModesBytes, 48.0);
        assertThat(speakingModesBytes).as("SpeakingMode.getModes(1) B/op").isLessThanOrEqualTo(48.0);

        ThreadLocalReason.resetCurrent();
        double noopReasonBytes = measureBytesPerOp(6000, 20000, () -> {
            try (ThreadLocalReason.Closable c = ThreadLocalReason.closable(null)) {
                blackhole = c;
            }
        });
        logMetric("ThreadLocalReason.closable(null)", noopReasonBytes, 8.0);
        assertThat(noopReasonBytes).as("ThreadLocalReason.closable(null) B/op").isLessThanOrEqualTo(8.0);

        UserImpl userWithDiscrim = new UserImpl(1L, null).setDiscriminator((short) 42);
        double discrimBytes = measureBytesPerOp(6000, 20000, () -> {
            blackhole = userWithDiscrim.getDiscriminator();
        });
        logMetric("UserImpl.getDiscriminator()", discrimBytes, 96.0);
        assertThat(discrimBytes).as("UserImpl.getDiscriminator() B/op").isLessThanOrEqualTo(96.0);

        DataArray lazyItems = DataArray.empty();
        for (int i = 0; i < 40; i++) {
            lazyItems.add(DataObject.empty()
                    .put("id", String.valueOf(100000000000000000L + i))
                    .put("name", "item-" + i));
        }
        DataObject largeFrame = DataObject.empty()
                .put("op", 0)
                .put("t", "GUILD_CREATE")
                .put("d", DataObject.empty().put("id", "987654321098765432").put("items", lazyItems));
        String largeJsonStr = largeFrame.toString();
        byte[] largeEtfBytes = largeFrame.toETF();

        double lazyJsonPartialBytes = measureBytesPerOp(3000, 10000, () -> {
            DataObject obj = DataObject.fromJson(largeJsonStr, true, true);
            blackhole = obj.getInt("op")
                    + obj.getString("t").length()
                    + obj.getObject("d").getString("id").length();
        });
        logMetric("DataObject.fromJson(String) lazy partial", lazyJsonPartialBytes, 1_500.0);
        assertThat(lazyJsonPartialBytes)
                .as("DataObject.fromJson(String) lazy partial B/op")
                .isLessThanOrEqualTo(1_500.0);

        double lazyEtfPartialBytes = measureBytesPerOp(3000, 10000, () -> {
            DataObject obj = DataObject.fromETF(largeEtfBytes, true, true);
            blackhole = obj.getInt("op")
                    + obj.getString("t").length()
                    + obj.getObject("d").getString("id").length();
        });
        logMetric("DataObject.fromETF(byte[]) lazy partial", lazyEtfPartialBytes, 1_500.0);
        assertThat(lazyEtfPartialBytes)
                .as("DataObject.fromETF(byte[]) lazy partial B/op")
                .isLessThanOrEqualTo(1_500.0);

        InterfacedEventManager eventManager = new InterfacedEventManager();
        eventManager.register(new ListenerAdapter() {
            @Override
            public void onShutdown(ShutdownEvent event) {
                blackhole = event;
            }
        });
        for (int i = 0; i < 3; i++) {
            eventManager.register(new ListenerAdapter() {
                @Override
                public void onReady(ReadyEvent event) {
                    blackhole = event;
                }
            });
        }
        GenericEvent dispatchEvent = new ShutdownEvent(Mockito.mock(JDA.class), OffsetDateTime.MIN, 1000);
        double eventDispatchBytes = measureBytesPerOp(10000, 20000, () -> eventManager.handle(dispatchEvent));
        logMetric("EventManager + 4 ListenerAdapters", eventDispatchBytes, 8.0);
        assertThat(eventDispatchBytes)
                .as("EventManager + 4 ListenerAdapters B/op")
                .isLessThanOrEqualTo(8.0);
    }
}
