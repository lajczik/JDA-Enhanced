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

package net.dv8tion.jda.internal.requests;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.*;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.*;
import io.netty.handler.codec.http.websocketx.*;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.internal.PlatformDependent;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import net.dv8tion.jda.api.GatewayEncoding;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDAInfo;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.audio.hooks.ConnectionListener;
import net.dv8tion.jda.api.audio.hooks.ConnectionStatus;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.events.ExceptionEvent;
import net.dv8tion.jda.api.events.RawGatewayEvent;
import net.dv8tion.jda.api.events.session.*;
import net.dv8tion.jda.api.exceptions.ParsingException;
import net.dv8tion.jda.api.managers.AudioManager;
import net.dv8tion.jda.api.requests.CloseCode;
import net.dv8tion.jda.api.utils.Compression;
import net.dv8tion.jda.api.utils.MiscUtil;
import net.dv8tion.jda.api.utils.NettyConfig;
import net.dv8tion.jda.api.utils.SessionController;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.api.utils.data.DataType;
import net.dv8tion.jda.api.utils.data.etf.ExTermEncoder;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.audio.ConnectionRequest;
import net.dv8tion.jda.internal.audio.ConnectionStage;
import net.dv8tion.jda.internal.handle.*;
import net.dv8tion.jda.internal.managers.AudioManagerImpl;
import net.dv8tion.jda.internal.managers.PresenceImpl;
import net.dv8tion.jda.internal.utils.*;
import net.dv8tion.jda.internal.utils.cache.AbstractCacheView;
import net.dv8tion.jda.internal.utils.compress.ZlibStreamDecoder;
import net.dv8tion.jda.internal.utils.compress.ZstdStreamDecoder;
import org.slf4j.Logger;
import org.slf4j.MDC;

import java.io.IOException;
import java.lang.invoke.VarHandle;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.channels.ClosedChannelException;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

import javax.annotation.Nonnull;

public class WebSocketClient {
    public static final ThreadLocal<Boolean> WS_THREAD = ThreadLocal.withInitial(() -> false);
    public static final Logger LOG = JDALogger.getLog(WebSocketClient.class);

    protected static final String INVALIDATE_REASON = "INVALIDATE_SESSION";
    protected static final long IDENTIFY_BACKOFF = TimeUnit.SECONDS.toMillis(SessionController.IDENTIFY_DELAY);
    private static final int PAYLOAD_HIGH_WATERMARK = 512;
    private static final int PAYLOAD_LOW_WATERMARK = 256;
    protected final JDAImpl api;
    protected final JDA.ShardInfo shardInfo;
    protected final Map<String, SocketHandler> handlers = new Object2ObjectOpenHashMap<>();
    protected final Compression compression;
    protected final int gatewayIntents;
    protected final MemberChunkManager chunkManager;
    protected final GatewayEncoding encoding;
    protected final ScheduledExecutorService executor;
    protected final ReentrantLock reconnectLock = new ReentrantLock();
    protected final ReentrantLock connectLock = new ReentrantLock();
    protected final Condition reconnectCondvar = reconnectLock.newCondition();
    protected final Queue<Object> payloadQueue = PlatformDependent.newMpscQueue();
    private final GatewayPayloadWorker payloadWorker = new GatewayPayloadWorker();
    private final AtomicInteger pendingPayloadCount = new AtomicInteger();
    // Guarded by its own monitor, this includes the state of the requests.
    // Never look up entities or call listeners while holding it.
    protected final Long2ObjectMap<ConnectionRequest> queuedAudioConnections = new Long2ObjectOpenHashMap<>();
    protected final Queue<DataObject> chunkSyncQueue = new ConcurrentLinkedQueue<>();
    protected final Queue<DataObject> ratelimitQueue = new ConcurrentLinkedQueue<>();
    protected final AtomicInteger messagesSent = new AtomicInteger(0);
    private final Object ratelimitResetLock = new Object();
    private final AtomicBoolean readPaused = new AtomicBoolean(false);
    public volatile Channel channel;
    protected EventLoopGroup group;
    protected boolean ownsEventLoopGroup;
    protected volatile CloseFrameInfo serverCloseFrame;
    protected volatile CloseFrameInfo clientCloseFrame;
    protected String traceMetadata = null;
    protected volatile String sessionId = null;
    protected String resumeUrl = null;
    protected volatile Future<?> keepAliveThread;
    protected boolean initiating;
    protected int missedHeartbeats = 0;
    protected int reconnectTimeoutS = 2;
    protected volatile long heartbeatStartTime;
    protected long identifyTime = 0;
    protected volatile long ratelimitResetTime;
    protected volatile boolean shutdown = false;
    protected boolean shouldReconnect;
    protected boolean handleIdentifyRateLimit = false;
    protected boolean connected = false;
    protected volatile boolean printedRateLimitMessage = false;
    protected volatile boolean sentAuthInfo = false;
    protected boolean firstInit = true;
    protected boolean processingReady = true;
    protected volatile ConnectNode connectNode;
    private WebSocketSendingThread ratelimitThread;

    public WebSocketClient(JDAImpl api, Compression compression, int gatewayIntents, GatewayEncoding encoding) {
        this.api = api;
        this.executor = api.getGatewayPool();
        this.shardInfo = api.getShardInfo();
        this.compression = compression;
        this.gatewayIntents = gatewayIntents;
        this.chunkManager = new MemberChunkManager(this);
        this.encoding = encoding;
        this.shouldReconnect = api.isAutoReconnect();
        this.connectNode = new StartingNode();
        setupHandlers();
        try {
            api.getSessionController().appendSession(connectNode);
        } catch (RuntimeException | Error e) {
            LOG.error("Failed to append new session to session controller queue. Shutting down!", e);
            this.api.setStatus(JDA.Status.SHUTDOWN);
            this.api.handleEvent(new ShutdownEvent(api, OffsetDateTime.now(), 1006));
            if (e instanceof RuntimeException) {
                throw (RuntimeException) e;
            } else {
                throw (Error) e;
            }
        }
    }

    public JDA getJDA() {
        return api;
    }

    public void setAutoReconnect(boolean reconnect) {
        this.shouldReconnect = reconnect;
    }

    public boolean isConnected() {
        return connected;
    }

    public int getGatewayIntents() {
        return gatewayIntents;
    }

    public MemberChunkManager getChunkManager() {
        return chunkManager;
    }

    public void ready() {
        if (initiating) {
            initiating = false;
            processingReady = false;
            if (firstInit) {
                firstInit = false;
                if (api.getGuilds().size() >= 2000) // Show large warning when connected to >=2000 guilds
                {
                    JDAImpl.LOG.warn(" __      __ _    ___  _  _  ___  _  _   ___  _ ");
                    JDAImpl.LOG.warn(" \\ \\    / //_\\  | _ \\| \\| ||_ _|| \\| | / __|| |");
                    JDAImpl.LOG.warn("  \\ \\/\\/ // _ \\ |   /| .` | | | | .` || (_ ||_|");
                    JDAImpl.LOG.warn("   \\_/\\_//_/ \\_\\|_|_\\|_|\\_||___||_|\\_| \\___|(_)");
                    JDAImpl.LOG.warn("You're running a session with over 2000 connected");
                    JDAImpl.LOG.warn("guilds. You should shard the connection in order");
                    JDAImpl.LOG.warn("to split the load or things like resuming");
                    JDAImpl.LOG.warn("connection might not work as expected.");
                    JDAImpl.LOG.warn("For more info see https://git.io/vrFWP");
                }
                JDAImpl.LOG.info("Finished Loading!");
                api.handleEvent(new ReadyEvent(api));
            } else {
                updateAudioManagerReferences();
                JDAImpl.LOG.info("Finished (Re)Loading!");
                api.handleEvent(new SessionRecreateEvent(api));
            }
        } else {
            JDAImpl.LOG.debug("Successfully resumed Session!");
            api.handleEvent(new SessionResumeEvent(api));
        }
        api.setStatus(JDA.Status.CONNECTED);
    }

    public boolean isReady() {
        return !initiating;
    }

    public boolean isSession() {
        return sessionId != null;
    }

    public void handle(List<DataObject> events) {
        events.forEach(this::onDispatch);
    }

    private static void releasePayload(Object item) {
        ReferenceCountUtil.safeRelease(item instanceof ByteBuf b ? b : ((TextPayload) item).buffer);
    }

    public void send(DataObject message) {
        ratelimitQueue.add(message);
        signalSendingThread();
    }

    public void cancelChunkRequest(String nonce) {
        chunkSyncQueue.removeIf(it -> it.getString("nonce", "").equals(nonce));
    }

    public void sendChunkRequest(DataObject request) {
        chunkSyncQueue.add(request);
        signalSendingThread();
    }

    private void signalSendingThread() {
        WebSocketSendingThread t = this.ratelimitThread;
        if (t != null) {
            t.signal();
        }
    }

    boolean hasQueuedAudioConnections() {
        synchronized (queuedAudioConnections) {
            return !queuedAudioConnections.isEmpty();
        }
    }

    protected void setupSendingThread() {
        ratelimitThread = new WebSocketSendingThread(this);
        ratelimitThread.start();
    }

    public void close() {
        close(1000, null);
    }

    public void close(int code) {
        close(code, null);
    }

    protected boolean send(DataObject message, boolean skipQueue) {
        Channel ch = this.channel;
        if (!connected || ch == null || !ch.isActive()) {
            return false;
        }

        long now = System.currentTimeMillis();

        if (this.ratelimitResetTime <= now) {
            synchronized (ratelimitResetLock) {
                if (this.ratelimitResetTime <= now) {
                    this.messagesSent.set(0);
                    this.ratelimitResetTime = now + 60000; // 60 seconds
                    this.printedRateLimitMessage = false;
                }
            }
        }

        // Allows 115 messages to be sent before limiting.
        if (this.messagesSent.get() <= 115 || (skipQueue && this.messagesSent.get() <= 119)) {
            if (LOG.isTraceEnabled()) {
                String redactedMessage = message.toString().replace(getToken(), "<REDACTED>");
                LOG.trace("<- {}", redactedMessage);
            }
            int initialCapacity = (encoding == GatewayEncoding.ETF) ? 128 : 96;
            ByteBuf buf = ch.alloc().buffer(initialCapacity);
            if (encoding == GatewayEncoding.ETF) {
                buf.writeByte(131);
                ExTermEncoder.pack(buf, message.toMap());
                ch.writeAndFlush(new BinaryWebSocketFrame(buf), ch.voidPromise());
            } else {
                SerializationUtil.writeJson(buf, message.toMap());
                ch.writeAndFlush(new TextWebSocketFrame(buf), ch.voidPromise());
            }
            this.messagesSent.getAndIncrement();
            return true;
        } else {
            if (!printedRateLimitMessage) {
                LOG.warn(
                        "Hit the WebSocket RateLimit! This can be caused by too many presence or voice status updates (connect/disconnect/mute/deaf). "
                                + "Regular: {} Voice: {} Chunking: {}",
                        ratelimitQueue.size(),
                        queuedAudioConnections.size(),
                        chunkSyncQueue.size());
                printedRateLimitMessage = true;
            }
            return false;
        }
    }

    public void close(int code, String reason) {
        Channel ch = this.channel;
        if (ch != null && ch.isActive()) {
            this.clientCloseFrame = new CloseFrameInfo(code, reason);
            NettyUtils.closeWebSocket(ch, code, reason);
        }
    }

    /*
     * ### Start Internal methods ###
     */

    protected void clearCloseFrames() {
        serverCloseFrame = null;
        clientCloseFrame = null;
    }

    protected void onShutdown(int rawCloseCode) {
        clearCloseFrames();
        api.shutdownInternals(new ShutdownEvent(api, OffsetDateTime.now(), rawCloseCode));
    }

    public void shutdown() {
        WebSocketSendingThread sendingThread;
        boolean callOnShutdown;
        reconnectLock.lock();
        try {
            if (shutdown) {
                return;
            }
            shutdown = true;
            shouldReconnect = false;
            if (connectNode != null) {
                api.getSessionController().removeSession(connectNode);
            }
            boolean wasConnected = connected;
            close(1000, "Shutting down");
            reconnectCondvar.signalAll(); // signal reconnect attempts to stop
            sendingThread = ratelimitThread;
            ratelimitThread = null;
            callOnShutdown = !wasConnected;
        } finally {
            reconnectLock.unlock();
        }

        if (ownsEventLoopGroup && group != null) {
            group.shutdownGracefully();
        }

        if (sendingThread != null) {
            sendingThread.shutdown();
        }
        payloadWorker.shutdownNow();

        if (callOnShutdown) {
            onShutdown(1000);
        }
    }

    public void onConnected(HttpHeaders headers) {
        api.setStatus(JDA.Status.CONNECTING_TO_WEBSOCKET);
        if (sessionId == null) {
            String transport = this.channel != null ? this.channel.getClass().getSimpleName() : "Unknown";
            LOG.info("Connected to WebSocket (Transport: {}, Compression: {})", transport, compression);
            // Log which intents are used on debug level since most people won't know how to
            // use the
            // binary output anyway
            LOG.debug("Connected with gateway intents: {}", Integer.toBinaryString(gatewayIntents));
        } else {
            // no need to log for resume here
            LOG.debug("Connected to WebSocket");
        }
        connected = true;
        // reconnectTimeoutS = 2; We will reset this when the session was started
        // successfully
        // (ready/resume)
        messagesSent.set(0);
        ratelimitResetTime = System.currentTimeMillis() + 60000;
    }

    public void onDisconnected(
            CloseFrameInfo serverCloseFrame, CloseFrameInfo clientCloseFrame, boolean closedByServer) {
        sentAuthInfo = false;
        connected = false;
        Thread.ofVirtual()
                .name(api.getIdentifierString() + " MainWS-ReconnectThread")
                .start(() -> handleDisconnect(serverCloseFrame, clientCloseFrame, closedByServer));
    }

    private void handleDisconnect(
            CloseFrameInfo serverCloseFrame, CloseFrameInfo clientCloseFrame, boolean closedByServer) {
        api.setStatus(JDA.Status.DISCONNECTED);
        CloseCode closeCode = null;
        int rawCloseCode = 1005;
        // When we get 1000 from remote close we will try to resume
        // as apparently discord doesn't understand what "graceful disconnect" means
        boolean isInvalidate = false;

        if (keepAliveThread != null) {
            keepAliveThread.cancel(false);
            keepAliveThread = null;
        }
        if (closedByServer && serverCloseFrame != null) {
            rawCloseCode = serverCloseFrame.statusCode();
            String rawCloseReason = serverCloseFrame.reason();
            closeCode = CloseCode.from(rawCloseCode);
            if (closeCode == CloseCode.RATE_LIMITED) {
                LOG.error(
                        "WebSocket connection closed due to ratelimit! Sent more than 120 websocket messages in under 60 seconds!");
            } else if (closeCode == CloseCode.UNKNOWN_ERROR) {
                LOG.error("WebSocket connection closed due to server error! {}: {}", rawCloseCode, rawCloseReason);
            } else if (closeCode != null) {
                LOG.debug("WebSocket connection closed with code {}", closeCode);
            } else if (rawCloseReason != null) {
                LOG.warn("WebSocket connection closed with code {}: {}", rawCloseCode, rawCloseReason);
            } else {
                LOG.warn("WebSocket connection closed with unknown meaning for close-code {}", rawCloseCode);
            }
        } else if (clientCloseFrame != null) {
            rawCloseCode = clientCloseFrame.statusCode();
            if (rawCloseCode == 1000 && INVALIDATE_REASON.equals(clientCloseFrame.reason())) {
                // When we close with 1000 we properly dropped our session due to invalidation
                // in that case we can be sure that resume will not work and instead we
                // invalidate
                // and reconnect here
                isInvalidate = true;
            }
        }

        // null is considered -reconnectable- as we do not know the close-code meaning
        boolean closeCodeIsReconnect = closeCode == null || closeCode.isReconnect();
        if (!shouldReconnect || !closeCodeIsReconnect || executor.isShutdown()) // we should not reconnect
        {
            if (ratelimitThread != null) {
                ratelimitThread.shutdown();
                ratelimitThread = null;
            }

            if (!closeCodeIsReconnect) {
                // it is possible that a token can be invalidated due to too many reconnect
                // attempts
                // or that a bot reached a new shard minimum and cannot connect with the current
                // settings
                // if that is the case we have to drop our connection and inform the user with a
                // fatal error message
                LOG.error(
                        "WebSocket connection was closed and cannot be recovered due to identification issues\n{}",
                        closeCode);

                // Forward the close reason to any hooks to awaitStatus / awaitReady
                // Since people cannot read logs, we have to explicitly forward this error.
                switch (closeCode) {
                    case SHARDING_REQUIRED:
                    case INVALID_SHARD:
                        api.shutdownReason = ShutdownReason.INVALID_SHARDS;
                        break;
                    case DISALLOWED_INTENTS:
                        api.shutdownReason = ShutdownReason.DISALLOWED_INTENTS;
                        break;
                    case GRACEFUL_CLOSE:
                        break;
                    default:
                        api.shutdownReason = new ShutdownReason("Connection closed with code " + closeCode);
                }
            }

            onShutdown(rawCloseCode);
        } else {
            if (isInvalidate) {
                invalidate(); // 1000 means our session is dropped so we cannot resume
            }
            api.handleEvent(new SessionDisconnectEvent(
                    api, serverCloseFrame, clientCloseFrame, closedByServer, OffsetDateTime.now()));
            try {
                handleReconnect(rawCloseCode);
            } catch (InterruptedException e) {
                LOG.error("Failed to resume due to interrupted thread", e);
                invalidate();
                queueReconnect();
            }
        }
    }

    private void handleReconnect(int code) throws InterruptedException {
        if (sessionId == null) {
            if (handleIdentifyRateLimit) {
                long backoff = calculateIdentifyBackoff();
                if (backoff > 0) {
                    // it seems that most of the time this is already sub-0 when we reach this point
                    LOG.error("Encountered IDENTIFY Rate Limit! Waiting {} milliseconds before trying again!", backoff);
                    Thread.sleep(backoff);
                } else {
                    LOG.error("Encountered IDENTIFY Rate Limit!");
                }
            }
            LOG.warn("Got disconnected from WebSocket (Code {}). Appending to reconnect queue", code);
            queueReconnect();
        } else // if resume is possible
        {
            LOG.debug("Got disconnected from WebSocket (Code: {}). Attempting to resume session", code);
            reconnect();
        }
    }

    protected void connect() {
        connectLock.lock();
        try {
            clearCloseFrames();
            if (api.getStatus() != JDA.Status.ATTEMPTING_TO_RECONNECT) {
                api.setStatus(JDA.Status.CONNECTING_TO_WEBSOCKET);
            }
            if (shutdown) {
                throw new RejectedExecutionException("JDA is shutdown!");
            }
            initiating = true;

            Channel pendingChannel = null;
            try {
                if (compression == Compression.ZSTD && !Compression.ZSTD.isSupported()) {
                    throw new IllegalStateException(
                            "ZSTD compression is not supported on this classpath (missing zstd-jni dependency)");
                }
                String gatewayUrl = resumeUrl != null ? resumeUrl : api.getGatewayUrl();
                gatewayUrl = IOUtil.addQuery(
                        gatewayUrl,
                        "encoding",
                        encoding.name().toLowerCase(Locale.ROOT),
                        "v",
                        JDAInfo.DISCORD_GATEWAY_VERSION);
                if (compression != Compression.NONE) {
                    gatewayUrl = IOUtil.addQuery(gatewayUrl, "compress", compression.getKey());
                }

                URI uri = URI.create(gatewayUrl);
                String scheme = uri.getScheme() == null ? "wss" : uri.getScheme();
                String host = uri.getHost() == null ? "127.0.0.1" : uri.getHost();
                int defaultPort = "ws".equalsIgnoreCase(scheme) ? 80 : 443;
                final int port = uri.getPort() != -1 ? uri.getPort() : defaultPort;
                boolean ssl = "wss".equalsIgnoreCase(scheme);
                final SslContext sslCtx;
                if (ssl) {
                    sslCtx = NettyUtils.createSslContext();
                } else {
                    sslCtx = null;
                }

                NettyConfig nettyConfig = api.getNettyConfig();
                this.group = api.getWebsocketEventLoopGroup();
                this.ownsEventLoopGroup = false;
                this.readPaused.set(false);

                HttpHeaders customHeaders = new DefaultHttpHeaders();
                customHeaders.add(HttpHeaderNames.USER_AGENT, api.getRequester().getUserAgent());

                WebSocketClientHandshaker handshaker =
                        NettyUtils.newHandshaker(uri, customHeaders, nettyConfig.getMaxFramePayloadLength());

                CompletableFuture<Void> handshakeFuture = new CompletableFuture<>();

                Bootstrap b = new Bootstrap();
                b.group(group);
                NettyUtils.configureBootstrap(b, nettyConfig);
                b.handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ChannelPipeline p = ch.pipeline();
                        if (sslCtx != null) {
                            p.addLast("ssl", sslCtx.newHandler(ch.alloc(), host, port));
                        }
                        p.addLast("idle-handler", new IdleStateHandler(120, 0, 0, TimeUnit.SECONDS));
                        p.addLast("http-codec", new HttpClientCodec());
                        p.addLast(
                                "http-aggregator",
                                new HttpObjectAggregator(nettyConfig.getHttpAggregatorMaxContentLength()));
                        if (compression == Compression.ZSTD) {
                            p.addLast("zstd-decoder", new ZstdStreamDecoder(api.getMaxBufferSize()));
                        } else if (compression == Compression.ZLIB) {
                            p.addLast("zlib-decoder", new ZlibStreamDecoder(api.getMaxBufferSize()));
                        }
                        p.addLast("ws-handler", new GatewayWebSocketHandler(handshaker, handshakeFuture));
                    }
                });

                ChannelFuture connectFuture = b.connect(host, port);
                pendingChannel = connectFuture.channel();
                this.channel = pendingChannel;
                connectFuture.addListener((ChannelFutureListener) future -> {
                    if (!future.isSuccess()) {
                        handshakeFuture.completeExceptionally(future.cause());
                    }
                });
                try {
                    handshakeFuture.get(15, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    throw e.getCause() != null ? e.getCause() : e;
                }
            } catch (Throwable e) {
                if (pendingChannel != null) {
                    pendingChannel.close();
                    if (NettyUtils.isSameChannel(this.channel, pendingChannel)) {
                        this.channel = null;
                    }
                }
                resumeUrl = null;
                api.resetGatewayUrl();
                if (e instanceof RuntimeException) {
                    throw (RuntimeException) e;
                } else if (e instanceof Error) {
                    throw (Error) e;
                }
                throw new IllegalStateException(e);
            }
        } finally {
            connectLock.unlock();
        }
    }

    protected void queueReconnect() {
        try {
            this.api.setStatus(JDA.Status.RECONNECT_QUEUED);
            this.connectNode = new ReconnectNode();
            this.api.getSessionController().appendSession(connectNode);
        } catch (IllegalStateException ex) {
            LOG.error("Reconnect queue rejected session. Shutting down...");
            this.api.setStatus(JDA.Status.SHUTDOWN);
            this.api.handleEvent(new ShutdownEvent(api, OffsetDateTime.now(), 1006));
        }
    }

    protected void reconnect() throws InterruptedException {
        reconnect(false);
    }

    /**
     * This method is used to start the reconnect of the JDA instance.
     * It is public for access from SessionReconnectQueue extensions.
     *
     * @param callFromQueue
     *                      whether this was in SessionReconnectQueue and got polled
     */
    public void reconnect(boolean callFromQueue) throws InterruptedException {
        Set<MDC.MDCCloseable> contextEntries = null;
        Map<String, String> previousContext = null;
        {
            ConcurrentMap<String, String> contextMap = api.getContextMap();
            if (callFromQueue && contextMap != null) {
                previousContext = MDC.getCopyOfContextMap();
                contextEntries = contextMap.entrySet().stream()
                        .map((entry) -> MDC.putCloseable(entry.getKey(), entry.getValue()))
                        .collect(Collectors.toSet());
            }
        }

        String message = "";
        if (callFromQueue) {
            message = String.format(
                    "Queue is attempting to reconnect a shard...%s ",
                    shardInfo != null ? " Shard: " + shardInfo.getShardString() : "");
        }
        if (sessionId != null) {
            reconnectTimeoutS = 0;
        }
        LOG.debug("{}Attempting to reconnect in {}s", message, reconnectTimeoutS);
        boolean isShutdown = MiscUtil.locked(reconnectLock, () -> {
            while (shouldReconnect) {
                api.setStatus(JDA.Status.WAITING_TO_RECONNECT);

                int delay = reconnectTimeoutS;
                // Exponential backoff, reset on session creation (ready/resume)
                reconnectTimeoutS =
                        reconnectTimeoutS == 0 ? 2 : Math.min(reconnectTimeoutS << 1, api.getMaxReconnectDelay());

                try {
                    // On shutdown, this condvar is notified and we stop reconnecting
                    reconnectCondvar.await(delay, TimeUnit.SECONDS);
                    if (!shouldReconnect) {
                        break;
                    }

                    handleIdentifyRateLimit = false;
                    api.setStatus(JDA.Status.ATTEMPTING_TO_RECONNECT);
                    LOG.debug("Attempting to reconnect!");
                    connect();
                    break;
                } catch (RejectedExecutionException | InterruptedException ex) {
                    // JDA has already been shutdown so we can stop here
                    return true;
                } catch (RuntimeException ex) {
                    LOG.debug("Reconnect failed with exception", ex);
                    LOG.warn("Reconnect failed! Next attempt in {}s", reconnectTimeoutS);
                }
            }
            return !shouldReconnect;
        });

        if (isShutdown) {
            LOG.debug("Reconnect cancelled due to shutdown.");
            shutdown();
        }

        if (contextEntries != null) {
            contextEntries.forEach(MDC.MDCCloseable::close);
        }
        if (previousContext != null) {
            previousContext.forEach(MDC::put);
        }
    }

    protected long calculateIdentifyBackoff() {
        long currentTime = System.currentTimeMillis();
        // calculate remaining backoff time since identify
        return (identifyTime + IDENTIFY_BACKOFF) - currentTime;
    }

    protected void setupKeepAlive(int timeout) {
        if (keepAliveThread != null) {
            keepAliveThread.cancel(false);
        }
        NettyUtils.configureReaderIdleTimeout(this.channel, Math.max(30_000L, timeout * 2L + 15_000L));
        keepAliveThread = executor.scheduleAtFixedRate(
                () -> {
                    api.setContext();
                    if (connected) {
                        sendKeepAlive();
                    }
                },
                0,
                timeout,
                TimeUnit.MILLISECONDS);
    }

    protected void sendKeepAlive() {
        DataObject keepAlivePacket =
                DataObject.empty(4).put("op", WebSocketCode.HEARTBEAT).put("d", api.getResponseTotal());

        if (missedHeartbeats >= 2) {
            missedHeartbeats = 0;
            LOG.warn("Missed 2 heartbeats! Trying to reconnect...");
            close(4900, "ZOMBIE CONNECTION");
        } else {
            missedHeartbeats += 1;
            send(keepAlivePacket, true);
            heartbeatStartTime = System.currentTimeMillis();
        }
    }

    protected void sendResume() {
        LOG.debug("Sending Resume-packet...");
        DataObject resume = DataObject.empty()
                .put("op", WebSocketCode.RESUME)
                .put(
                        "d",
                        DataObject.empty()
                                .put("session_id", sessionId)
                                .put("token", getToken())
                                .put("seq", api.getResponseTotal()));
        send(resume, true);
        // sentAuthInfo = true; set on RESUMED response as this could fail
        api.setStatus(JDA.Status.AWAITING_LOGIN_CONFIRMATION);
    }

    protected void sendIdentify() {
        LOG.debug("Sending Identify-packet...");
        PresenceImpl presenceObj = (PresenceImpl) api.getPresence();
        DataObject connectionProperties = DataObject.empty()
                .put("os", System.getProperty("os.name"))
                .put("browser", "JDA+")
                .put("device", "JDA+");
        DataObject payload = DataObject.empty()
                .put("presence", presenceObj.getFullPresence())
                .put("token", getToken())
                .put("properties", connectionProperties)
                .put("large_threshold", api.getLargeThreshold())
                .put("intents", gatewayIntents);

        DataObject identify =
                DataObject.empty().put("op", WebSocketCode.IDENTIFY).put("d", payload);
        if (shardInfo != null) {
            payload.put("shard", DataArray.empty().add(shardInfo.getShardId()).add(shardInfo.getShardTotal()));
        }
        send(identify, true);
        handleIdentifyRateLimit = true;
        identifyTime = System.currentTimeMillis();
        sentAuthInfo = true;
        signalSendingThread();
        api.setStatus(JDA.Status.AWAITING_LOGIN_CONFIRMATION);
    }

    protected void invalidate() {
        resumeUrl = null;
        sessionId = null;
        sentAuthInfo = false;

        chunkSyncQueue.clear();

        clearPendingPayloads();

        api.getGuildSetupController().clearCache();
        api.getGuildSetupController().cacheGuildsOnInvalidate(api.getGuildsView());

        api.getChannelsView().clear();

        api.getGuildsView().clear();
        api.getUsersView().clear();

        api.getEventCache().clear();
        chunkManager.clear();

        api.handleEvent(new SessionInvalidateEvent(api));
    }

    protected String getToken() {
        // all bot tokens are prefixed with "Bot "
        return api.getToken().substring("Bot ".length());
    }

    protected List<DataObject> convertPresencesReplace(long responseTotal, DataArray array) {
        // Needs special handling due to content of "d" being an array
        List<DataObject> output = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            DataObject presence = array.getObject(i);
            DataObject obj = DataObject.empty();
            obj.put("comment", "This was constructed from a PRESENCES_REPLACE payload")
                    .put("op", WebSocketCode.DISPATCH)
                    .put("s", responseTotal)
                    .put("d", presence)
                    .put("t", "PRESENCE_UPDATE");
            output.add(obj);
        }
        return output;
    }

    protected void handleEvent(DataObject content) {
        try {
            onEvent(content);
        } catch (Exception ex) {
            LOG.error("Encountered exception on lifecycle level\nJSON: {}", content, ex);
            api.handleEvent(new ExceptionEvent(api, ex, true));
        }
    }

    protected void updateAudioManagerReferences() {
        api.getGuildSetupController().clearReloadCandidates();
        AbstractCacheView<AudioManager> managerView = api.getAudioManagersView();
        // Iterate a snapshot, closing a connection acquires other locks and calls the user's listener
        List<AudioManager> managers = managerView.asList();
        if (!managers.isEmpty()) {
            LOG.trace("Updating AudioManager references");
        }

        for (AudioManager manager : managers) {
            long guildId = manager.getGuild().getIdLong();
            if (api.getGuildById(guildId) == null) {
                // We no longer have access to the guild that this audio manager was for. Set
                // the value to null.
                removeAudioConnection(guildId);
                ((AudioManagerImpl) manager)
                        .closeAudioConnection(ConnectionStatus.DISCONNECTED_REMOVED_DURING_RECONNECT);
                managerView.remove(guildId);
            }
        }
    }

    protected void onEvent(DataObject content) {
        if (!Boolean.TRUE.equals(WS_THREAD.get())) {
            WS_THREAD.set(Boolean.TRUE);
        }
        int opCode = content.getInt("op");

        if (!content.isNull("s")) {
            api.setResponseTotal(content.getInt("s"));
        }

        switch (opCode) {
            case WebSocketCode.DISPATCH -> onDispatch(content);
            case WebSocketCode.HEARTBEAT -> {
                LOG.debug("Got Keep-Alive request (OP 1). Sending response...");
                sendKeepAlive();
            }
            case WebSocketCode.RECONNECT -> {
                LOG.debug("Got Reconnect request (OP 7). Closing connection now...");
                close(4900, "OP 7: RECONNECT");
            }
            case WebSocketCode.INVALIDATE_SESSION -> {
                LOG.debug("Got Invalidate request (OP 9). Invalidating...");
                handleIdentifyRateLimit =
                        handleIdentifyRateLimit && System.currentTimeMillis() - identifyTime < IDENTIFY_BACKOFF;

                sentAuthInfo = false;
                boolean isResume = content.getBoolean("d");
                // When d: true we can wait a bit and then try to resume again
                // sending 4000 to not drop session
                int closeCode = isResume ? 4900 : 1000;
                if (isResume) {
                    LOG.debug("Session can be recovered... Closing and sending new RESUME request");
                } else {
                    invalidate();
                }

                close(closeCode, INVALIDATE_REASON);
            }
            case WebSocketCode.HELLO -> {
                LOG.debug("Got HELLO packet (OP 10). Initializing keep-alive.");
                DataObject data = content.getObject("d");
                setupKeepAlive(data.getInt("heartbeat_interval"));
                if (sessionId == null) {
                    sendIdentify();
                } else {
                    sendResume();
                }
            }
            case WebSocketCode.HEARTBEAT_ACK -> {
                LOG.trace("Got Heartbeat Ack (OP 11).");
                missedHeartbeats = 0;
                api.setGatewayPing(System.currentTimeMillis() - heartbeatStartTime);
            }
            default -> LOG.debug("Got unknown op-code: {} with content: {}", opCode, content);
        }
    }

    protected void onDispatch(DataObject raw) {
        String type = raw.getString("t");
        long responseTotal = api.getResponseTotal();

        if (!raw.isType("d", DataType.OBJECT)) {
            // Needs special handling due to content of "d" being an array
            if (type.equals("PRESENCES_REPLACE")) {
                DataArray payload = raw.getArray("d");
                List<DataObject> converted = convertPresencesReplace(responseTotal, payload);
                SocketHandler handler = getHandler("PRESENCE_UPDATE");
                LOG.trace("{} -> {}", type, payload);
                for (DataObject o : converted) {
                    handler.handle(responseTotal, o);
                    // Send raw event after cache has been updated - including comment
                    if (api.isRawEvents()) {
                        api.handleEvent(new RawGatewayEvent(api, responseTotal, o));
                    }
                }
            } else {
                LOG.debug("Received event with unhandled body type JSON: {}", raw);
            }
            return;
        }

        DataObject content = raw.getObject("d");
        LOG.trace("{} -> {}", type, content);

        JDAImpl jda = (JDAImpl) getJDA();
        try {
            switch (type) {
                // INIT types
                case "READY":
                    reconnectTimeoutS = 2;
                    api.setStatus(JDA.Status.LOADING_SUBSYSTEMS);
                    processingReady = true;
                    handleIdentifyRateLimit = false;
                    // first handle the ready payload before applying the session id
                    // this prevents a possible race condition with the cache of the guild setup
                    // controller
                    // otherwise the audio connection requests that are currently pending might be
                    // removed in the process
                    handlers.get("READY").handle(responseTotal, raw, content);
                    sessionId = content.getString("session_id");
                    resumeUrl = content.getString("resume_gateway_url", null);
                    traceMetadata = content.opt("_trace").map(String::valueOf).orElse(null);
                    LOG.debug("Received READY with _trace {}", traceMetadata);
                    break;
                case "RESUMED":
                    reconnectTimeoutS = 2;
                    sentAuthInfo = true;
                    signalSendingThread();
                    traceMetadata = content.opt("_trace").map(String::valueOf).orElse(traceMetadata);
                    if (!processingReady) {
                        initiating = false;
                        ready();
                    } else {
                        LOG.debug("Resumed while still processing initial ready");
                        jda.setStatus(JDA.Status.LOADING_SUBSYSTEMS);
                    }
                    break;
                default:
                    if (api.getGuildSetupController().hasUnavailableGuilds()) {
                        long guildId = content.getLong("guild_id", 0L);
                        if (api.isUnavailable(guildId)
                                && !type.equals("GUILD_CREATE")
                                && !type.equals("GUILD_DELETE")) {
                            LOG.debug("Ignoring {} for unavailable guild with id {}. JSON: {}", type, guildId, content);
                            break;
                        }
                    }
                    SocketHandler handler = handlers.get(type);
                    if (handler != null) {
                        handler.handle(responseTotal, raw, content);
                    } else {
                        LOG.debug("Unrecognized event:\n{}", raw);
                    }
            }
            // Send raw event after cache has been updated
            if (api.isRawEvents()) {
                api.handleEvent(new RawGatewayEvent(api, responseTotal, raw));
            }
        } catch (ParsingException ex) {
            LOG.warn(
                    "Got an unexpected Json-parse error. Please redirect the following message to the devs:\n\tJDA {}\n\t{}\n\t{} -> {}",
                    JDAInfo.VERSION,
                    ex.getMessage(),
                    type,
                    content,
                    ex);
        } catch (Exception ex) {
            LOG.error(
                    "Got an unexpected error. Please redirect the following message to the devs:\n\tJDA {}\n\t{} -> {}",
                    JDAInfo.VERSION,
                    type,
                    content,
                    ex);
        }

        if (responseTotal % EventCache.TIMEOUT_AMOUNT == 0) {
            jda.getEventCache().timeout(responseTotal);
        }
    }

    public void onTextMessage(ByteBuf data) {
        boolean deduplicate = api.getSessionConfig().isStringDeduplication();
        boolean lazy = api.getSessionConfig().isLazyParsing();
        handleEvent(DataObject.fromJson(data, deduplicate, lazy));
    }

    public void handleError(Throwable cause) {
        if (cause instanceof SocketTimeoutException || (cause.getCause() instanceof SocketTimeoutException)) {
            LOG.debug("Socket timed out");
        } else if (cause instanceof IOException || (cause.getCause() instanceof IOException)) {
            LOG.debug("Encountered I/O error", cause);
        } else {
            LOG.error("There was an error in the WebSocket connection. Trace: {}", traceMetadata, cause);
            api.handleEvent(new ExceptionEvent(api, cause, true));
        }
    }

    protected ConnectionRequest getNextAudioConnectRequest() {
        // Don't try to setup audio connections before JDA has finished loading.
        if (sessionId == null) {
            return null;
        }

        long now = System.currentTimeMillis();
        List<ConnectionRequest> dueRequests = null;
        synchronized (queuedAudioConnections) {
            for (ConnectionRequest audioRequest : queuedAudioConnections.values()) {
                if (audioRequest.getNextAttemptEpoch() < now) {
                    if (dueRequests == null) {
                        dueRequests = new ArrayList<>(queuedAudioConnections.size());
                    }
                    dueRequests.add(audioRequest);
                }
            }
        }
        if (dueRequests == null) {
            return null;
        }

        // The checks look up entities and call the user's listener, so they must not hold the monitor
        ConnectionRequest request = null;
        for (ConnectionRequest audioRequest : dueRequests) {
            long guildId = audioRequest.getGuildIdLong();
            // Check if the guild is ready
            Guild guild = api.getGuildById(guildId);
            if (guild == null) {
                // Not yet ready, check if the guild is known to this shard
                GuildSetupController controller = api.getGuildSetupController();
                if (!controller.isKnown(guildId)) {
                    // The guild is not tracked anymore
                    // -> we can't connect the audio channel
                    LOG.debug("Removing audio connection request because the guild has been removed. {}", audioRequest);
                    synchronized (queuedAudioConnections) {
                        queuedAudioConnections.remove(guildId, audioRequest);
                    }
                }
                continue;
            }

            ConnectionStage stage;
            long channelId;
            synchronized (queuedAudioConnections) {
                stage = audioRequest.getStage();
                channelId = audioRequest.getChannelId();
            }
            if (stage != ConnectionStage.DISCONNECT) {
                // Check if we can connect to the target channel
                AudioChannel channel = (AudioChannel) guild.getGuildChannelById(channelId);
                ConnectionStatus failure = null;
                if (channel == null) {
                    failure = ConnectionStatus.DISCONNECTED_CHANNEL_DELETED;
                } else if (!guild.getSelfMember().hasPermission(channel, Permission.VOICE_CONNECT)) {
                    failure = ConnectionStatus.DISCONNECTED_LOST_PERMISSION;
                }

                if (failure != null) {
                    if (removeFailedAudioRequest(audioRequest, channelId)) {
                        ConnectionListener listener = guild.getAudioManager().getConnectionListener();
                        if (listener != null) {
                            listener.onStatusChange(failure);
                        }
                    }
                    continue;
                }
            }
            // This will take the first result
            if (request == null) {
                request = audioRequest;
            }
        }

        return request;
    }

    // Returns false if the request was replaced or changed since the target channel was checked
    private boolean removeFailedAudioRequest(ConnectionRequest request, long channelId) {
        synchronized (queuedAudioConnections) {
            return request.getStage() != ConnectionStage.DISCONNECT
                    && request.getChannelId() == channelId
                    && queuedAudioConnections.remove(request.getGuildIdLong(), request);
        }
    }

    public void onBinaryMessage(ByteBuf binary) {
        boolean deduplicate = api.getSessionConfig().isStringDeduplication();
        boolean lazy = api.getSessionConfig().isLazyParsing();
        if (encoding == GatewayEncoding.ETF) {
            handleEvent(DataObject.fromETF(binary, deduplicate, lazy));
        } else {
            handleEvent(DataObject.fromJson(binary, deduplicate, lazy));
        }
    }

    public void queueAudioReconnect(AudioChannel channel) {
        long guildId = channel.getGuild().getIdLong();
        synchronized (queuedAudioConnections) {
            ConnectionRequest request = queuedAudioConnections.get(guildId);

            if (request == null) {
                // If no request, then just reconnect
                request = new ConnectionRequest(channel, ConnectionStage.RECONNECT);
                queuedAudioConnections.put(guildId, request);
            } else {
                // If there is a request we change it to reconnect, no matter what it is
                request.setStage(ConnectionStage.RECONNECT);
            }
            // in all cases, update to this channel
            request.setChannel(channel);
        }
        signalSendingThread();
    }

    public void queueAudioConnect(AudioChannel channel) {
        long guildId = channel.getGuild().getIdLong();
        synchronized (queuedAudioConnections) {
            ConnectionRequest request = queuedAudioConnections.get(guildId);

            if (request == null) {
                // starting a whole new connection
                request = new ConnectionRequest(channel, ConnectionStage.CONNECT);
                queuedAudioConnections.put(guildId, request);
            } else if (request.getStage() == ConnectionStage.DISCONNECT) {
                // if planned to disconnect, we want to reconnect
                request.setStage(ConnectionStage.RECONNECT);
            }

            // in all cases, update to this channel
            request.setChannel(channel);
        }
        signalSendingThread();
    }

    public void queueAudioDisconnect(Guild guild) {
        long guildId = guild.getIdLong();
        synchronized (queuedAudioConnections) {
            ConnectionRequest request = queuedAudioConnections.get(guildId);

            if (request == null) {
                // If we do not have a request
                queuedAudioConnections.put(guildId, new ConnectionRequest(guild));
            } else {
                // If we have a request, change to DISCONNECT
                request.setStage(ConnectionStage.DISCONNECT);
            }
        }
        signalSendingThread();
    }

    public ConnectionRequest updateAudioConnection(long guildId, AudioChannel connectedChannel) {
        return updateAudioConnection0(guildId, connectedChannel);
    }

    public ConnectionRequest removeAudioConnection(long guildId) {
        // This will only be used by GuildDeleteHandler to ensure that
        // no further voice state updates are sent for this Guild
        synchronized (queuedAudioConnections) {
            return queuedAudioConnections.remove(guildId);
        }
    }

    @SuppressWarnings("fallthrough")
    public ConnectionRequest updateAudioConnection0(long guildId, AudioChannel connectedChannel) {
        // Called by VoiceStateUpdateHandler when we receive a response from discord
        // about our request to CONNECT or DISCONNECT.
        // "stage" should never be RECONNECT here thus we don't check for that case
        synchronized (queuedAudioConnections) {
            ConnectionRequest request = queuedAudioConnections.get(guildId);

            if (request == null) {
                return null;
            }
            ConnectionStage requestStage = request.getStage();
            if (connectedChannel == null) {
                // If we got an update that DISCONNECT happened
                // -> If it was on RECONNECT we now switch to CONNECT
                // -> If it was on DISCONNECT we can now remove it
                // -> Otherwise we ignore it
                switch (requestStage) {
                    case DISCONNECT:
                        return queuedAudioConnections.remove(guildId);
                    case RECONNECT:
                        request.setStage(ConnectionStage.CONNECT);
                        request.setNextAttemptEpoch(System.currentTimeMillis());
                    default:
                        return null;
                }
            } else if (requestStage == ConnectionStage.CONNECT) {
                // If the removeRequest was related to a channel that isn't the currently queued
                // request, then don't remove it.
                if (request.getChannelId() == connectedChannel.getIdLong()) {
                    return queuedAudioConnections.remove(guildId);
                }
            }
            // If the channel is not the one we are looking for!
            return null;
        }
    }

    public Map<String, SocketHandler> getHandlers() {
        return handlers;
    }

    @SuppressWarnings("unchecked")
    public <T extends SocketHandler> T getHandler(String type) {
        try {
            return (T) handlers.get(type);
        } catch (ClassCastException e) {
            throw new IllegalStateException(e);
        }
    }

    protected void setupHandlers() {
        SocketHandler.NOPHandler nopHandler = new SocketHandler.NOPHandler(api);
        handlers.put("APPLICATION_COMMAND_PERMISSIONS_UPDATE", new ApplicationCommandPermissionsUpdateHandler(api));
        handlers.put("AUTO_MODERATION_RULE_CREATE", new AutoModRuleHandler(api, "CREATE"));
        handlers.put("AUTO_MODERATION_RULE_UPDATE", new AutoModRuleHandler(api, "UPDATE"));
        handlers.put("AUTO_MODERATION_RULE_DELETE", new AutoModRuleHandler(api, "DELETE"));
        handlers.put("AUTO_MODERATION_ACTION_EXECUTION", new AutoModExecutionHandler(api));
        handlers.put("CHANNEL_CREATE", new ChannelCreateHandler(api));
        handlers.put("CHANNEL_DELETE", new ChannelDeleteHandler(api));
        handlers.put("CHANNEL_UPDATE", new ChannelUpdateHandler(api));
        handlers.put("ENTITLEMENT_CREATE", new EntitlementCreateHandler(api));
        handlers.put("ENTITLEMENT_UPDATE", new EntitlementUpdateHandler(api));
        handlers.put("ENTITLEMENT_DELETE", new EntitlementDeleteHandler(api));
        handlers.put("GUILD_AUDIT_LOG_ENTRY_CREATE", new GuildAuditLogEntryCreateHandler(api));
        handlers.put("GUILD_BAN_ADD", new GuildBanHandler(api, true));
        handlers.put("GUILD_BAN_REMOVE", new GuildBanHandler(api, false));
        handlers.put("GUILD_CREATE", new GuildCreateHandler(api));
        handlers.put("GUILD_DELETE", new GuildDeleteHandler(api));
        handlers.put("GUILD_EMOJIS_UPDATE", new GuildEmojisUpdateHandler(api));
        handlers.put("GUILD_SCHEDULED_EVENT_CREATE", new ScheduledEventCreateHandler(api));
        handlers.put("GUILD_SCHEDULED_EVENT_UPDATE", new ScheduledEventUpdateHandler(api));
        handlers.put("GUILD_SCHEDULED_EVENT_DELETE", new ScheduledEventDeleteHandler(api));
        handlers.put("GUILD_SCHEDULED_EVENT_USER_ADD", new ScheduledEventUserHandler(api, true));
        handlers.put("GUILD_SCHEDULED_EVENT_USER_REMOVE", new ScheduledEventUserHandler(api, false));
        handlers.put("GUILD_MEMBER_ADD", new GuildMemberAddHandler(api));
        handlers.put("GUILD_MEMBER_REMOVE", new GuildMemberRemoveHandler(api));
        handlers.put("GUILD_MEMBER_UPDATE", new GuildMemberUpdateHandler(api));
        handlers.put("GUILD_MEMBERS_CHUNK", new GuildMembersChunkHandler(api));
        handlers.put("GUILD_ROLE_CREATE", new GuildRoleCreateHandler(api));
        handlers.put("GUILD_ROLE_DELETE", new GuildRoleDeleteHandler(api));
        handlers.put("GUILD_ROLE_UPDATE", new GuildRoleUpdateHandler(api));
        handlers.put("GUILD_SYNC", new GuildSyncHandler(api));
        handlers.put("GUILD_STICKERS_UPDATE", new GuildStickersUpdateHandler(api));
        handlers.put("GUILD_SOUNDBOARD_SOUND_CREATE", new GuildSoundboardSoundCreateHandler(api));
        GuildSoundboardSoundUpdateHandler soundboardSoundUpdateHandler = new GuildSoundboardSoundUpdateHandler(api);
        handlers.put("GUILD_SOUNDBOARD_SOUND_UPDATE", soundboardSoundUpdateHandler);
        handlers.put(
                "GUILD_SOUNDBOARD_SOUNDS_UPDATE",
                new GuildSoundboardSoundsUpdateHandler(api, soundboardSoundUpdateHandler));
        handlers.put("GUILD_SOUNDBOARD_SOUND_DELETE", new GuildSoundboardSoundDeleteHandler(api));
        handlers.put("VOICE_CHANNEL_EFFECT_SEND", new VoiceChannelEffectSendHandler(api));
        handlers.put("GUILD_UPDATE", new GuildUpdateHandler(api));
        handlers.put("INTERACTION_CREATE", new InteractionCreateHandler(api));
        handlers.put("INVITE_CREATE", new InviteCreateHandler(api));
        handlers.put("INVITE_DELETE", new InviteDeleteHandler(api));
        handlers.put("MESSAGE_CREATE", new MessageCreateHandler(api));
        handlers.put("MESSAGE_DELETE", new MessageDeleteHandler(api));
        handlers.put("MESSAGE_DELETE_BULK", new MessageBulkDeleteHandler(api));
        handlers.put("MESSAGE_REACTION_ADD", new MessageReactionHandler(api, true));
        handlers.put("MESSAGE_REACTION_REMOVE", new MessageReactionHandler(api, false));
        handlers.put("MESSAGE_REACTION_REMOVE_ALL", new MessageReactionBulkRemoveHandler(api));
        handlers.put("MESSAGE_REACTION_REMOVE_EMOJI", new MessageReactionClearEmojiHandler(api));
        handlers.put("MESSAGE_POLL_VOTE_ADD", new MessagePollVoteHandler(api, true));
        handlers.put("MESSAGE_POLL_VOTE_REMOVE", new MessagePollVoteHandler(api, false));
        handlers.put("MESSAGE_UPDATE", new MessageUpdateHandler(api));
        handlers.put("PRESENCE_UPDATE", new PresenceUpdateHandler(api));
        handlers.put("READY", new ReadyHandler(api));
        handlers.put("STAGE_INSTANCE_CREATE", new StageInstanceCreateHandler(api));
        handlers.put("STAGE_INSTANCE_DELETE", new StageInstanceDeleteHandler(api));
        handlers.put("STAGE_INSTANCE_UPDATE", new StageInstanceUpdateHandler(api));
        handlers.put("THREAD_CREATE", new ThreadCreateHandler(api));
        handlers.put("THREAD_DELETE", new ThreadDeleteHandler(api));
        handlers.put("THREAD_LIST_SYNC", new ThreadListSyncHandler(api));
        handlers.put("THREAD_MEMBERS_UPDATE", new ThreadMembersUpdateHandler(api));
        handlers.put("THREAD_MEMBER_UPDATE", new ThreadMemberUpdateHandler(api));
        handlers.put("THREAD_UPDATE", new ThreadUpdateHandler(api));
        handlers.put("TYPING_START", new TypingStartHandler(api));
        handlers.put("USER_UPDATE", new UserUpdateHandler(api));
        handlers.put("VOICE_SERVER_UPDATE", new VoiceServerUpdateHandler(api));
        handlers.put("VOICE_STATE_UPDATE", new VoiceStateUpdateHandler(api));
        handlers.put("VOICE_CHANNEL_STATUS_UPDATE", new VoiceChannelStatusUpdateHandler(api));

        // Unused events
        handlers.put("CHANNEL_PINS_ACK", nopHandler);
        handlers.put("CHANNEL_PINS_UPDATE", nopHandler);
        handlers.put("GUILD_INTEGRATIONS_UPDATE", nopHandler);
        handlers.put("PRESENCES_REPLACE", nopHandler);
        handlers.put("WEBHOOKS_UPDATE", nopHandler);
    }

    protected void queuePayload(ByteBuf buf, boolean isBinary) {
        if (enqueuePayload(buf, isBinary) > 0) {
            payloadWorker.signal();
        }
    }

    private int enqueuePayload(ByteBuf buf, boolean isBinary) {
        if (payloadWorker.isShutdown()) {
            return -1;
        }
        buf.retain();
        Object item = isBinary ? buf : new TextPayload(buf);
        int queued = pendingPayloadCount.incrementAndGet();
        if (!payloadQueue.offer(item)) {
            pendingPayloadCount.decrementAndGet();
            releasePayload(item);
            return -1;
        }
        if (payloadWorker.isShutdown()) {
            payloadWorker.drainAfterShutdown();
            return -1;
        }
        Channel ch = this.channel;
        if (ch != null && ch.isActive() && queued >= PAYLOAD_HIGH_WATERMARK && readPaused.compareAndSet(false, true)) {
            if (pendingPayloadCount.get() <= PAYLOAD_LOW_WATERMARK) {
                readPaused.compareAndSet(true, false);
            } else if (readPaused.get()) {
                ch.config().setAutoRead(false);
            }
        }
        return queued;
    }

    private void clearPendingPayloads() {
        Object item;
        while ((item = payloadQueue.poll()) != null) {
            pendingPayloadCount.decrementAndGet();
            releasePayload(item);
        }
    }

    private void resumeReadIfNeeded() {
        if (readPaused.get()
                && pendingPayloadCount.get() <= PAYLOAD_LOW_WATERMARK
                && readPaused.compareAndSet(true, false)) {
            Channel ch = this.channel;
            if (ch != null && ch.isActive()) {
                ch.eventLoop().execute(() -> {
                    if (ch.isActive()) {
                        ch.config().setAutoRead(true);
                    }
                });
            }
        }
    }

    private void processPayloadItem(Object item) {
        ByteBuf buf;
        boolean isBinary;
        if (item instanceof ByteBuf b) {
            buf = b;
            isBinary = true;
        } else {
            buf = ((TextPayload) item).buffer;
            isBinary = false;
        }
        try {
            if (isBinary) {
                onBinaryMessage(buf);
            } else {
                onTextMessage(buf);
            }
        } catch (Throwable t) {
            LOG.error("Encountered exception while processing gateway payload", t);
        } finally {
            ReferenceCountUtil.safeRelease(buf);
            pendingPayloadCount.decrementAndGet();
            resumeReadIfNeeded();
        }
    }

    private final class GatewayPayloadWorker implements Runnable {
        private static final int STATE_IDLE = 0;
        private static final int STATE_RUNNING = 1;
        private static final int STATE_PARKED = 2;
        private static final int STATE_SHUTDOWN = 3;

        private final Object shutdownDrainLock = new Object();
        private final AtomicInteger state = new AtomicInteger(STATE_IDLE);
        private volatile Thread workerThread;
        private boolean workerExited = false;

        boolean isShutdown() {
            return state.get() == STATE_SHUTDOWN;
        }

        void signal() {
            // Ensure JCTools MPSC lazySet producer stores are visible before checking worker state on weak CPUs (ARM64)
            VarHandle.fullFence();
            int s = state.get();
            if (s == STATE_SHUTDOWN) {
                return;
            }
            Thread t = workerThread;
            if (t == null) {
                t = startWorker();
                if (t == null) {
                    return;
                }
            }
            if (state.get() == STATE_PARKED && state.compareAndSet(STATE_PARKED, STATE_RUNNING)) {
                LockSupport.unpark(t);
            }
        }

        private Thread startWorker() {
            synchronized (shutdownDrainLock) {
                if (state.get() == STATE_SHUTDOWN) {
                    return null;
                }
                Thread t = this.workerThread;
                if (t == null && state.compareAndSet(STATE_IDLE, STATE_RUNNING)) {
                    t = new Thread(this, api.getIdentifierString() + " Gateway-Processor-Worker 1");
                    t.setDaemon(true);
                    this.workerThread = t;
                    t.start();
                }
                return t;
            }
        }

        void shutdownNow() {
            state.set(STATE_SHUTDOWN);
            Thread t = workerThread;
            if (t != null) {
                LockSupport.unpark(t);
                t.interrupt();
            }
            drainAfterShutdown();
            resumeReadIfNeeded();
        }

        void drainAfterShutdown() {
            synchronized (shutdownDrainLock) {
                if (workerThread == null || workerExited) {
                    clearPendingPayloads();
                }
            }
        }

        @Override
        public void run() {
            try {
                api.setContext();
                if (!Boolean.TRUE.equals(WS_THREAD.get())) {
                    WS_THREAD.set(Boolean.TRUE);
                }
                while (state.get() != STATE_SHUTDOWN) {
                    Object item;
                    while ((item = payloadQueue.poll()) != null) {
                        processPayloadItem(item);
                    }
                    resumeReadIfNeeded();

                    boolean hasMore = false;
                    for (int i = 0; i < 64; i++) {
                        if (!payloadQueue.isEmpty() || state.get() == STATE_SHUTDOWN) {
                            hasMore = true;
                            break;
                        }
                        Thread.onSpinWait();
                    }
                    if (hasMore) {
                        continue;
                    }

                    if (state.compareAndSet(STATE_RUNNING, STATE_PARKED)) {
                        if (!payloadQueue.isEmpty() || state.get() == STATE_SHUTDOWN) {
                            state.compareAndSet(STATE_PARKED, STATE_RUNNING);
                            continue;
                        }
                        LockSupport.park(this);
                        state.compareAndSet(STATE_PARKED, STATE_RUNNING);
                    }
                }
            } finally {
                synchronized (shutdownDrainLock) {
                    clearPendingPayloads();
                    workerExited = true;
                }
                resumeReadIfNeeded();
            }
        }
    }

    private static final class TextPayload {
        final ByteBuf buffer;

        TextPayload(ByteBuf buffer) {
            this.buffer = buffer;
        }
    }

    private class GatewayWebSocketHandler extends SimpleChannelInboundHandler<Object> {
        private final WebSocketClientHandshaker handshaker;
        private final CompletableFuture<Void> handshakeFuture;
        private boolean disconnectedHandled = false;
        private boolean pendingPayloadWakeup = false;

        public GatewayWebSocketHandler(WebSocketClientHandshaker handshaker, CompletableFuture<Void> handshakeFuture) {
            this.handshaker = handshaker;
            this.handshakeFuture = handshakeFuture;
        }

        private void flushPendingWakeup() {
            if (pendingPayloadWakeup) {
                pendingPayloadWakeup = false;
                payloadWorker.signal();
            }
        }

        private void queueCoalesced(ByteBuf buf, boolean isBinary) {
            int queued = enqueuePayload(buf, isBinary);
            if (queued >= 16) {
                pendingPayloadWakeup = false;
                payloadWorker.signal();
            } else if (queued > 0) {
                pendingPayloadWakeup = true;
            }
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            api.setContext();
            handshaker.handshake(ctx.channel());
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            flushPendingWakeup();
            api.setContext();
            if (!handshakeFuture.isDone()) {
                handshakeFuture.completeExceptionally(new ClosedChannelException());
            }
            if (!disconnectedHandled && NettyUtils.isSameChannel(ctx.channel(), WebSocketClient.this.channel)) {
                disconnectedHandled = true;
                dispatchDisconnect(() -> onDisconnected(
                        serverCloseFrame, clientCloseFrame, serverCloseFrame != null || clientCloseFrame == null));
            }
        }

        private void dispatchDisconnect(Runnable task) {
            if (!executor.isShutdown()) {
                try {
                    executor.execute(task);
                    return;
                } catch (RejectedExecutionException ignored) {
                    // Fall through to virtual thread if shutdownNow() raced concurrently
                }
            }
            Thread.ofVirtual()
                    .name(api.getIdentifierString() + " Shutdown-Disconnect")
                    .start(task);
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
            if (!handshaker.isHandshakeComplete()) {
                if (msg instanceof FullHttpResponse response) {
                    api.setContext();
                    NettyUtils.completeWebSocketHandshake(
                            ctx, handshaker, response, api.getNettyConfig().getMaxFramePayloadLength(), LOG);
                    handshakeFuture.complete(null);
                    onConnected(response.headers());
                    return;
                }
            }
            if (msg instanceof ByteBuf buf) {
                queueCoalesced(buf, true);
            } else if (msg instanceof WebSocketFrame frame) {
                switch (frame) {
                    case TextWebSocketFrame textFrame -> queueCoalesced(textFrame.content(), false);
                    case BinaryWebSocketFrame binaryFrame -> queueCoalesced(binaryFrame.content(), true);
                    case CloseWebSocketFrame closeFrame -> {
                        api.setContext();
                        int rawCode = closeFrame.statusCode();
                        String reason = closeFrame.reasonText();
                        if (NettyUtils.isSameChannel(ctx.channel(), WebSocketClient.this.channel)) {
                            serverCloseFrame = new CloseFrameInfo(rawCode, reason);
                            if (!disconnectedHandled) {
                                disconnectedHandled = true;
                                dispatchDisconnect(() -> onDisconnected(serverCloseFrame, clientCloseFrame, true));
                            }
                        }
                        NettyUtils.ackCloseFrame(ctx, closeFrame);
                    }
                    case PingWebSocketFrame pingFrame ->
                        ctx.writeAndFlush(
                                new PongWebSocketFrame(pingFrame.content().retain()), ctx.voidPromise());
                    case PongWebSocketFrame pongFrame -> {
                        missedHeartbeats = 0;
                        api.setGatewayPing(System.currentTimeMillis() - heartbeatStartTime);
                    }
                    default -> {}
                }
            }
        }

        @Override
        public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
            flushPendingWakeup();
            super.channelReadComplete(ctx);
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (evt instanceof IdleStateEvent idle && idle.state() == IdleState.READER_IDLE) {
                if (NettyUtils.isSameChannel(ctx.channel(), WebSocketClient.this.channel)) {
                    LOG.warn("WebSocket connection timed out waiting for inbound data; closing...");
                    close(4900, "READ IDLE TIMEOUT");
                } else {
                    ctx.close();
                }
                return;
            }
            super.userEventTriggered(ctx, evt);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            flushPendingWakeup();
            api.setContext();
            if (!handshakeFuture.isDone()) {
                handshakeFuture.completeExceptionally(cause);
            }
            if (NettyUtils.isSameChannel(ctx.channel(), WebSocketClient.this.channel)) {
                handleError(cause);
            }
            ctx.close();
        }
    }

    protected abstract class ConnectNode implements SessionController.SessionConnectNode {
        @Nonnull
        @Override
        public JDA getJDA() {
            return api;
        }

        @Nonnull
        @Override
        public JDA.ShardInfo getShardInfo() {
            return api.getShardInfo();
        }
    }

    protected class StartingNode extends ConnectNode {
        @Override
        public boolean isReconnect() {
            return false;
        }

        @Override
        public void run(boolean isLast) throws InterruptedException {
            boolean shouldConnect = MiscUtil.locked(reconnectLock, () -> {
                if (shutdown) {
                    return false;
                }
                setupSendingThread();
                return true;
            });
            if (!shouldConnect) {
                return;
            }
            connect();
            if (isLast) {
                return;
            }
            try {
                api.awaitStatus(JDA.Status.LOADING_SUBSYSTEMS, JDA.Status.RECONNECT_QUEUED);
            } catch (IllegalStateException ex) {
                close();
                LOG.debug("Shutdown while trying to connect");
            }
        }

        @Override
        public int hashCode() {
            return 31 * "C".hashCode() + getJDA().hashCode();
        }

        @Override
        public boolean equals(Object obj) {
            if (obj == this) {
                return true;
            }
            if (!(obj instanceof StartingNode node)) {
                return false;
            }
            return node.getJDA().equals(getJDA());
        }
    }

    protected class ReconnectNode extends ConnectNode {
        @Override
        public boolean isReconnect() {
            return true;
        }

        @Override
        public void run(boolean isLast) throws InterruptedException {
            if (shutdown) {
                return;
            }
            reconnect(true);
            if (isLast) {
                return;
            }
            try {
                api.awaitStatus(JDA.Status.LOADING_SUBSYSTEMS, JDA.Status.RECONNECT_QUEUED);
            } catch (IllegalStateException ex) {
                close();
                LOG.debug("Shutdown while trying to reconnect");
            }
        }

        @Override
        public int hashCode() {
            return 31 * "R".hashCode() + getJDA().hashCode();
        }

        @Override
        public boolean equals(Object obj) {
            if (obj == this) {
                return true;
            }
            if (!(obj instanceof ReconnectNode node)) {
                return false;
            }
            return node.getJDA().equals(getJDA());
        }
    }
}
