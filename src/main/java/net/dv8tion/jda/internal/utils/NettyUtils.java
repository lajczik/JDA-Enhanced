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

package net.dv8tion.jda.internal.utils;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.*;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.*;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshaker13;
import io.netty.handler.codec.http.websocketx.WebSocketVersion;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.timeout.IdleStateHandler;
import net.dv8tion.jda.api.utils.NettyConfig;
import net.dv8tion.jda.api.utils.SocketTransport;
import org.slf4j.Logger;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import reactor.netty.resources.LoopResources;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import javax.net.ssl.SSLException;

public class NettyUtils {
    private static final Logger log = JDALogger.getLog(NettyUtils.class);
    private static volatile SslContext defaultSslContext;

    @Nonnull
    public static String getTransportName(@Nullable SocketTransport transport) {
        return SocketTransport.resolve(transport).getDisplayName();
    }

    @Nonnull
    public static String getSslProviderName() {
        return "JDK";
    }

    @Nonnull
    public static Class<? extends SocketChannel> getSocketChannelClass() {
        return getSocketChannelClass(null);
    }

    @Nonnull
    public static Class<? extends SocketChannel> getSocketChannelClass(@Nullable SocketTransport transport) {
        return SocketTransport.resolve(transport).getSocketChannelClass();
    }

    @Nonnull
    public static Class<? extends DatagramChannel> getDatagramChannelClass() {
        return getDatagramChannelClass(null);
    }

    @Nonnull
    public static Class<? extends DatagramChannel> getDatagramChannelClass(@Nullable SocketTransport transport) {
        return SocketTransport.resolve(transport).getDatagramChannelClass();
    }

    @Nonnull
    public static IoHandlerFactory getIoHandlerFactory() {
        return getIoHandlerFactory(null);
    }

    @Nonnull
    public static IoHandlerFactory getIoHandlerFactory(@Nullable SocketTransport transport) {
        return SocketTransport.resolve(transport).createIoHandlerFactory();
    }

    @Nonnull
    public static EventLoopGroup createEventLoopGroup(int nThreads, @Nonnull ThreadFactory threadFactory) {
        return createEventLoopGroup(nThreads, threadFactory, null);
    }

    @Nonnull
    public static EventLoopGroup createEventLoopGroup(
            int nThreads, @Nonnull ThreadFactory threadFactory, @Nullable SocketTransport transport) {
        SocketTransport resolved = SocketTransport.resolve(transport);
        EventLoopGroup group =
                new MultiThreadIoEventLoopGroup(nThreads, threadFactory, resolved.createIoHandlerFactory());
        if (Boolean.getBoolean("jda.reactor.debug")) {
            log.debug("Created EventLoopGroup {} with {} threads (transport={})", group, nThreads, resolved);
        }
        return group;
    }

    @Nonnull
    public static SslContext createSslContext() throws SSLException {
        SslContext ctx = defaultSslContext;
        if (ctx == null) {
            synchronized (NettyUtils.class) {
                ctx = defaultSslContext;
                if (ctx == null) {
                    ctx = defaultSslContext = SslContextBuilder.forClient()
                            .sslProvider(SslProvider.JDK)
                            .build();
                }
            }
        }
        return ctx;
    }

    public static void configureBootstrap(@Nonnull Bootstrap bootstrap) {
        Checks.notNull(bootstrap, "Bootstrap");
        bootstrap
                .channel(getSocketChannelClass(null))
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .option(ChannelOption.ALLOCATOR, NettyConfig.getGlobalAllocator())
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, NettyConfig.DEFAULT_CONNECT_TIMEOUT_MILLIS);
    }

    public static void configureBootstrap(@Nonnull Bootstrap bootstrap, @Nonnull NettyConfig nettyConfig) {
        Checks.notNull(nettyConfig, "NettyConfig");
        bootstrap
                .channel(getSocketChannelClass(nettyConfig.getResolvedTransport()))
                .option(ChannelOption.TCP_NODELAY, nettyConfig.isTcpNoDelay())
                .option(ChannelOption.SO_KEEPALIVE, true)
                .option(ChannelOption.ALLOCATOR, nettyConfig.getByteBufAllocator())
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, nettyConfig.getConnectTimeoutMillis());
    }

    public static void completeWebSocketHandshake(
            @Nonnull ChannelHandlerContext ctx,
            @Nonnull WebSocketClientHandshaker handshaker,
            @Nonnull FullHttpResponse response,
            int maxFramePayloadLength,
            @Nonnull Logger handlerLog) {
        if (!response.status().equals(HttpResponseStatus.SWITCHING_PROTOCOLS)) {
            String body = response.content().toString(StandardCharsets.UTF_8);
            handlerLog.error(
                    "WebSocket handshake failed with status {}: {}\nHeaders: {}",
                    response.status(),
                    body,
                    response.headers());
        }
        handshaker.finishHandshake(ctx.channel(), response);
        ChannelPipeline pipeline = ctx.pipeline();
        ChannelHandler httpAggregator = pipeline.get("http-aggregator");
        if (httpAggregator != null) {
            pipeline.remove(httpAggregator);
        }
        if (pipeline.get("ws-aggregator") == null) {
            if (pipeline.get("ws-decoder") != null) {
                pipeline.addAfter(
                        "ws-decoder", "ws-aggregator", new FastWebSocketFrameAggregator(maxFramePayloadLength));
            } else {
                pipeline.addBefore(
                        ctx.name(), "ws-aggregator", new FastWebSocketFrameAggregator(maxFramePayloadLength));
            }
        }
    }

    @Nonnull
    public static WebSocketClientHandshaker newHandshaker(
            @Nonnull URI webSocketURL, @Nullable HttpHeaders customHeaders, int maxFramePayloadLength) {
        return new WebSocketClientHandshaker13(
                webSocketURL, WebSocketVersion.V13, null, false, customHeaders, maxFramePayloadLength) {
            @Override
            protected FullHttpRequest newHandshakeRequest() {
                FullHttpRequest request = super.newHandshakeRequest();
                request.headers().remove(HttpHeaderNames.ORIGIN);
                return request;
            }
        };
    }

    public static void closeWebSocket(@Nullable Channel channel, int code, @Nullable String reason) {
        if (channel != null && channel.isActive()) {
            if (channel.pipeline().get("ws-encoder") != null) {
                channel.writeAndFlush(new CloseWebSocketFrame(code, reason)).addListener(ChannelFutureListener.CLOSE);
            } else {
                channel.close();
            }
        }
    }

    public static void ackCloseFrame(@Nonnull ChannelHandlerContext ctx, @Nonnull CloseWebSocketFrame closeFrame) {
        if (ctx.channel().isActive() && ctx.pipeline().get("ws-encoder") != null) {
            int rawCode = closeFrame.statusCode();
            int echoCode = (rawCode == 1000 || (rawCode >= 3000 && rawCode <= 4999)) ? rawCode : 1000;
            ctx.writeAndFlush(new CloseWebSocketFrame(echoCode, "")).addListener(ChannelFutureListener.CLOSE);
        } else {
            ctx.close();
        }
    }

    @SuppressWarnings("ReferenceEquality")
    public static boolean isSameChannel(@Nullable Channel a, @Nullable Channel b) {
        return a == b;
    }

    public static void configureReaderIdleTimeout(@Nullable Channel channel, long timeoutMillis) {
        if (channel == null || !channel.isActive() || timeoutMillis <= 0) {
            return;
        }
        ChannelPipeline pipeline = channel.pipeline();
        IdleStateHandler idleHandler = new IdleStateHandler(timeoutMillis, 0, 0, TimeUnit.MILLISECONDS);
        if (pipeline.get("idle-handler") != null) {
            pipeline.replace("idle-handler", "idle-handler", idleHandler);
        } else if (pipeline.get("ssl") != null) {
            pipeline.addAfter("ssl", "idle-handler", idleHandler);
        } else {
            pipeline.addFirst("idle-handler", idleHandler);
        }
    }

    // Disposes an HttpClient by disposing its underlying connection provider and loop resources.
    public static void disposeHttpClient(@Nullable HttpClient client) {
        if (client == null) {
            return;
        }
        if (Boolean.getBoolean("jda.reactor.debug")) {
            log.debug("Disposing HttpClient {}", client);
        }
        try {
            ConnectionProvider provider = client.configuration().connectionProvider();
            if (provider != null && !provider.isDisposed()) {
                provider.dispose();
                if (Boolean.getBoolean("jda.reactor.debug")) {
                    log.debug("Disposed ConnectionProvider {}", provider);
                }
            }
        } catch (Exception ignored) {
        }
        try {
            LoopResources loops = client.configuration().loopResources();
            if (loops != null && !loops.isDisposed()) {
                loops.dispose();
                if (Boolean.getBoolean("jda.reactor.debug")) {
                    log.debug("Disposed LoopResources {}", loops);
                }
            }
        } catch (Exception ignored) {
        }
    }
}
