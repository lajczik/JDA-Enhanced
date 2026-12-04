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

import com.github.luben.zstd.ZstdOutputStream;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.ContinuationWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshakerFactory;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.ResourceLeakDetector;
import net.dv8tion.jda.api.utils.FileProxy;
import net.dv8tion.jda.api.utils.NettyConfig;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.utils.FastWebSocketFrameAggregator;
import net.dv8tion.jda.internal.utils.NettyUtils;
import net.dv8tion.jda.internal.utils.compress.ZlibStreamDecoder;
import net.dv8tion.jda.internal.utils.compress.ZstdStreamDecoder;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class NettyPipelineAuditTest {
    @Test
    void testFileProxyCompressionRespectsNettyConfigAndDoesNotLeakOnCancel() throws Exception {
        ResourceLeakDetector.Level previousLevel = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        AtomicReference<String> lastAcceptEncoding = new AtomicReference<>();

        byte[] rawPayload = ("{\"ok\":true,\"pad\":\"" + "X".repeat(8192) + "\"}").getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream gzipBaos = new ByteArrayOutputStream();
        try (GZIPOutputStream gzos = new GZIPOutputStream(gzipBaos)) {
            gzos.write(rawPayload);
        }
        byte[] gzipPayload = gzipBaos.toByteArray();

        DisposableServer server = HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .handle((req, res) -> {
                    String acceptEncoding = req.requestHeaders().get(HttpHeaderNames.ACCEPT_ENCODING);
                    lastAcceptEncoding.set(acceptEncoding);
                    if (acceptEncoding != null && acceptEncoding.contains("gzip")) {
                        return res.header(HttpHeaderNames.CONTENT_ENCODING, HttpHeaderValues.GZIP)
                                .sendByteArray(Mono.just(gzipPayload));
                    }
                    return res.sendByteArray(Mono.just(rawPayload));
                })
                .bindNow();

        NettyConfig compressedConfig = NettyConfig.getDefault(true);
        NettyConfig plainConfig = NettyConfig.getDefault(false);
        Scheduler pausedScheduler = Schedulers.newSingle("audit-cancel");
        try {
            String baseUrl = "http://127.0.0.1:" + server.port() + "/test.json";

            // 1. With httpCompression=false, client must NOT send Accept-Encoding: gzip and receives plain bytes
            // cleanly
            FileProxy plainProxy = new FileProxy(baseUrl)
                    .withClient(plainConfig.getHttpClient())
                    .withScheduler(Schedulers.immediate());
            ByteBuf plainBuf = plainProxy.downloadAsByteBuf().get(10, TimeUnit.SECONDS);
            try {
                assertThat(lastAcceptEncoding.get()).isNull();
                assertThat(DataObject.fromJson(plainBuf).getBoolean("ok")).isTrue();
            } finally {
                plainBuf.release();
            }

            // 2. With httpCompression=true, client negotiates compression and transparently decompresses
            FileProxy compProxy = new FileProxy(baseUrl)
                    .withClient(compressedConfig.getHttpClient())
                    .withScheduler(Schedulers.immediate());
            ByteBuf compBuf = compProxy.downloadAsByteBuf().get(10, TimeUnit.SECONDS);
            try {
                assertThat(lastAcceptEncoding.get()).contains("gzip");
                assertThat(DataObject.fromJson(compBuf).getBoolean("ok")).isTrue();
            } finally {
                compBuf.release();
            }

            // 3. Cancellation mid-flight under PARANOID leak detector must discard retained ByteBuf without leaking
            List<String> leakLogs =
                    TestHelper.captureLogging(LoggerFactory.getLogger(ResourceLeakDetector.class), () -> {
                        for (int i = 0; i < 20; i++) {
                            CountDownLatch pauseGate = new CountDownLatch(1);
                            pausedScheduler.schedule(() -> {
                                try {
                                    pauseGate.await(2, TimeUnit.SECONDS);
                                } catch (InterruptedException ignored) {
                                }
                            });
                            FileProxy cancellingProxy = new FileProxy(baseUrl)
                                    .withClient(compressedConfig.getHttpClient())
                                    .withScheduler(pausedScheduler);
                            CompletableFuture<ByteBuf> fut = cancellingProxy.downloadAsByteBuf();
                            try {
                                Thread.sleep(10);
                            } catch (InterruptedException ignored) {
                            }
                            fut.cancel(true);
                            pauseGate.countDown();
                        }
                        System.gc();
                        try {
                            Thread.sleep(50);
                        } catch (InterruptedException ignored) {
                        }
                    });
            assertThat(leakLogs).noneMatch(msg -> msg.contains("LEAK:"));
        } finally {
            pausedScheduler.dispose();
            compressedConfig.close();
            plainConfig.close();
            server.disposeNow();
            ResourceLeakDetector.setLevel(previousLevel);
        }
    }

    @Test
    void testWebSocketHandshakeCloseAckAndIdleTimeoutOverRealTcp() throws Exception {
        EventLoopGroup serverGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        EventLoopGroup clientGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        CountDownLatch serverReceivedAckClose = new CountDownLatch(1);
        AtomicReference<Integer> echoedCloseCode = new AtomicReference<>();
        AtomicReference<Channel> serverPeerChannel = new AtomicReference<>();

        try {
            ServerBootstrap sb = new ServerBootstrap()
                    .group(serverGroup)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline()
                                    .addLast(new HttpServerCodec())
                                    .addLast(new HttpObjectAggregator(65536))
                                    .addLast(new SimpleChannelInboundHandler<Object>() {
                                        @Override
                                        protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
                                            if (msg instanceof FullHttpRequest req) {
                                                WebSocketServerHandshakerFactory factory =
                                                        new WebSocketServerHandshakerFactory(
                                                                "ws://127.0.0.1/ws", null, false, 65536);
                                                WebSocketServerHandshaker serverHandshaker = factory.newHandshaker(req);
                                                serverPeerChannel.set(ctx.channel());
                                                serverHandshaker
                                                        .handshake(ctx.channel(), req)
                                                        .addListener(f -> ctx.writeAndFlush(
                                                                new TextWebSocketFrame("{\"hello\":1}")));
                                            } else if (msg instanceof CloseWebSocketFrame close) {
                                                echoedCloseCode.set(close.statusCode());
                                                serverReceivedAckClose.countDown();
                                                ctx.close();
                                            }
                                        }
                                    });
                        }
                    });

            Channel serverChannel = sb.bind("127.0.0.1", 0).sync().channel();
            int port = ((InetSocketAddress) serverChannel.localAddress()).getPort();
            try {
                // 1. Handshake + FastWebSocketFrameAggregator insertion + server CloseWebSocketFrame echo
                URI uri = URI.create("ws://127.0.0.1:" + port + "/ws");
                WebSocketClientHandshaker handshaker = NettyUtils.newHandshaker(uri, new DefaultHttpHeaders(), 65536);
                CompletableFuture<String> firstMsg = new CompletableFuture<>();
                CountDownLatch idleTriggered = new CountDownLatch(1);

                Bootstrap cb = new Bootstrap()
                        .group(clientGroup)
                        .channel(NioSocketChannel.class)
                        .handler(new ChannelInitializer<SocketChannel>() {
                            @Override
                            protected void initChannel(SocketChannel ch) {
                                ch.pipeline()
                                        .addLast("http-codec", new HttpClientCodec())
                                        .addLast("http-aggregator", new HttpObjectAggregator(65536))
                                        .addLast("ws-handler", new SimpleChannelInboundHandler<Object>() {
                                            @Override
                                            public void channelActive(ChannelHandlerContext ctx) {
                                                handshaker.handshake(ctx.channel());
                                            }

                                            @Override
                                            protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
                                                if (!handshaker.isHandshakeComplete()
                                                        && msg instanceof FullHttpResponse res) {
                                                    NettyUtils.completeWebSocketHandshake(
                                                            ctx,
                                                            handshaker,
                                                            res,
                                                            65536,
                                                            LoggerFactory.getLogger(NettyPipelineAuditTest.class));
                                                    NettyUtils.configureReaderIdleTimeout(ctx.channel(), 150);
                                                    return;
                                                }
                                                if (msg instanceof TextWebSocketFrame text) {
                                                    firstMsg.complete(text.text());
                                                } else if (msg instanceof CloseWebSocketFrame close) {
                                                    NettyUtils.ackCloseFrame(ctx, close);
                                                }
                                            }

                                            @Override
                                            public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                                                if (evt instanceof IdleStateEvent idle
                                                        && idle.state() == IdleState.READER_IDLE) {
                                                    idleTriggered.countDown();
                                                }
                                            }
                                        });
                            }
                        });

                Channel clientCh = cb.connect("127.0.0.1", port).sync().channel();
                try {
                    assertThat(firstMsg.get(5, TimeUnit.SECONDS)).isEqualTo("{\"hello\":1}");
                    assertThat(clientCh.pipeline().get("http-aggregator")).isNull();
                    assertThat(clientCh.pipeline().get("ws-aggregator"))
                            .isInstanceOf(FastWebSocketFrameAggregator.class);
                    assertThat(idleTriggered.await(3, TimeUnit.SECONDS)).isTrue();

                    // Server initiates CloseWebSocketFrame(4004) -> client echoes CloseWebSocketFrame(4004) via
                    // ackCloseFrame
                    serverPeerChannel.get().writeAndFlush(new CloseWebSocketFrame(4004, "server-close"));
                    assertThat(serverReceivedAckClose.await(3, TimeUnit.SECONDS))
                            .isTrue();
                    assertThat(echoedCloseCode.get()).isEqualTo(4004);
                } finally {
                    clientCh.close().syncUninterruptibly();
                }

                // 2. closeWebSocket before handshake must NOT fail HttpClientCodec
                EmbeddedChannel preHandshakeChannel = new EmbeddedChannel(new HttpClientCodec());
                List<String> codecErrors = TestHelper.captureLogging(() -> {
                    NettyUtils.closeWebSocket(preHandshakeChannel, 1000, "early");
                    preHandshakeChannel.runPendingTasks();
                });
                assertThat(preHandshakeChannel.isActive()).isFalse();
                assertThat(codecErrors).noneMatch(m -> m.contains("UnsupportedMessageTypeException"));
            } finally {
                serverChannel.close().syncUninterruptibly();
            }
        } finally {
            serverGroup.shutdownGracefully();
            clientGroup.shutdownGracefully();
        }
    }

    @Test
    void testZstdMultiFlushAndZlibAdaptiveAllocationWithCompositeFragments() throws Exception {
        ResourceLeakDetector.Level previousLevel = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        try {
            // > 64 KB payload so ZstdStreamDecoder exercises both !scratch.hasRemaining() drain AND multi-flush
            String largeJson = "{\"op\":0,\"t\":\"GUILD_CREATE\",\"d\":{\"blob\":\"" + "Z".repeat(90_000) + "\"}}";
            String smallJson = "{\"op\":11}";

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            ZstdOutputStream zos = new ZstdOutputStream(baos, 3);
            zos.setCloseFrameOnFlush(false);

            zos.write(smallJson.getBytes(StandardCharsets.UTF_8));
            zos.flush();
            byte[] smallComp = baos.toByteArray();
            baos.reset();

            zos.write(largeJson.getBytes(StandardCharsets.UTF_8));
            zos.flush();
            byte[] largeComp = baos.toByteArray();
            zos.close();

            EmbeddedChannel channel =
                    new EmbeddedChannel(new FastWebSocketFrameAggregator(1024 * 1024), new ZstdStreamDecoder());
            try {
                // Small unfragmented direct frame
                ByteBuf smallBuf = PooledByteBufAllocator.DEFAULT
                        .directBuffer(smallComp.length)
                        .writeBytes(smallComp);
                assertThat(channel.writeInbound(new BinaryWebSocketFrame(smallBuf)))
                        .isTrue();
                ByteBuf smallOut = channel.readInbound();
                try {
                    assertThat(DataObject.fromJson(smallOut).getInt("op")).isEqualTo(11);
                } finally {
                    smallOut.release();
                }

                // Large fragmented WebSocket frame (forces CompositeByteBuf multi-slice into ZstdStreamDecoder)
                int split = largeComp.length / 2;
                ByteBuf frag1 =
                        PooledByteBufAllocator.DEFAULT.directBuffer(split).writeBytes(largeComp, 0, split);
                ByteBuf frag2 = PooledByteBufAllocator.DEFAULT
                        .directBuffer(largeComp.length - split)
                        .writeBytes(largeComp, split, largeComp.length - split);
                assertThat(channel.writeInbound(new BinaryWebSocketFrame(false, 0, frag1)))
                        .isFalse();
                assertThat(channel.writeInbound(new ContinuationWebSocketFrame(true, 0, frag2)))
                        .isTrue();

                ByteBuf largeOut = channel.readInbound();
                assertThat(largeOut).isNotNull();
                try {
                    DataObject obj = DataObject.fromJson(largeOut);
                    assertThat(obj.getObject("d").getString("blob")).hasSize(90_000);
                } finally {
                    largeOut.release();
                }
            } finally {
                channel.finishAndReleaseAll();
            }

            // Zlib small-frame initial allocation stays compact (<= 512 bytes floor instead of 2048 bytes)
            EmbeddedChannel zlibChannel = new EmbeddedChannel(new ZlibStreamDecoder());
            try {
                java.util.zip.Deflater def = new java.util.zip.Deflater();
                byte[] deflated = new byte[128];
                def.setInput(smallJson.getBytes(StandardCharsets.UTF_8));
                def.finish();
                int len = def.deflate(deflated);
                def.end();
                byte[] syncFlushed = new byte[len + 4];
                System.arraycopy(deflated, 0, syncFlushed, 0, len);
                syncFlushed[len] = 0x00;
                syncFlushed[len + 1] = 0x00;
                syncFlushed[len + 2] = (byte) 0xFF;
                syncFlushed[len + 3] = (byte) 0xFF;

                ByteBuf zBuf = PooledByteBufAllocator.DEFAULT
                        .directBuffer(syncFlushed.length)
                        .writeBytes(syncFlushed);
                assertThat(zlibChannel.writeInbound(new BinaryWebSocketFrame(zBuf)))
                        .isTrue();
                ByteBuf zOut = zlibChannel.readInbound();
                try {
                    assertThat(zOut.capacity()).isLessThanOrEqualTo(512);
                    assertThat(DataObject.fromJson(zOut).getInt("op")).isEqualTo(11);
                } finally {
                    zOut.release();
                }
            } finally {
                zlibChannel.finishAndReleaseAll();
            }
        } finally {
            ResourceLeakDetector.setLevel(previousLevel);
        }
    }
}
