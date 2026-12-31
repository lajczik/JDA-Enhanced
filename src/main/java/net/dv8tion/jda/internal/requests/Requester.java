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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.timeout.ReadTimeoutException;
import io.netty.util.AsciiString;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.ReferenceCounted;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.requests.*;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.utils.JDALogger;
import net.dv8tion.jda.internal.utils.config.AuthorizationConfig;
import net.dv8tion.jda.internal.utils.requestbody.ByteBufRequestBody;
import net.dv8tion.jda.internal.utils.requestbody.RequestBody;
import org.slf4j.Logger;
import org.slf4j.MDC;
import reactor.core.publisher.Mono;
import reactor.netty.channel.AbortedException;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.HttpClientRequest;

import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map.Entry;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import javax.net.ssl.SSLPeerUnverifiedException;

public class Requester {
    public static final Logger LOG = JDALogger.getLog(Requester.class);
    public static final RequestBody EMPTY_BODY = new ByteBufRequestBody(Unpooled.EMPTY_BUFFER, null);
    private static final int[] RETRY_ERROR_CODES = {
        502, // bad gateway
        503, // service temporarily unavailable
        504, // gateway timeout
        520, // web server returns an unknown error
        521, // web server is down
        522, // connection timed out
        523, // origin is unreachable
        524, // a timeout occurred
        529, // The service is overloaded
    };
    private static final AsciiString X_RATELIMIT_PRECISION = AsciiString.cached("x-ratelimit-precision");
    private static final AsciiString MILLISECOND = AsciiString.cached("millisecond");
    private static final AsciiString CF_RAY = AsciiString.cached("cf-ray");

    protected final JDAImpl api;
    protected final AuthorizationConfig authConfig;
    private final RestRateLimiter rateLimiter;
    private final String baseUrl;
    private final String userAgent;
    private final Consumer<? super HttpClientRequest> customBuilder;

    private final HttpClient httpClient;
    private final HttpClient configuredHttpClient;
    private final HttpClient.RequestSender[] methodSenders;

    // when we actually set the shard info we can also set the mdc context map,
    // before it makes no sense
    private boolean isContextReady = false;
    private ConcurrentMap<String, String> contextMap = null;

    private volatile boolean retryOnTimeout = false;

    public Requester(JDA api, AuthorizationConfig authConfig, RestConfig config, RestRateLimiter rateLimiter) {
        if (authConfig == null) {
            throw new NullPointerException("Provided config was null!");
        }

        this.authConfig = authConfig;
        this.api = (JDAImpl) api;
        this.rateLimiter = rateLimiter;
        this.baseUrl = config.getBaseUrl();
        this.userAgent = config.getUserAgent();
        this.customBuilder = config.getCustomBuilder();
        this.httpClient = this.api.getHttpClient();
        HttpClient prepared = null;
        if (this.httpClient != null) {
            prepared = this.httpClient.headers(headers -> headers.set(HttpHeaderNames.USER_AGENT, this.userAgent)
                    .set(HttpHeaderNames.AUTHORIZATION, this.authConfig.getToken())
                    .set(X_RATELIMIT_PRECISION, MILLISECOND));
        }
        this.configuredHttpClient = prepared != null ? prepared : this.httpClient;
        if (this.configuredHttpClient != null) {
            Method[] methods = Method.values();
            this.methodSenders = new HttpClient.RequestSender[methods.length];
            for (Method m : methods) {
                this.methodSenders[m.ordinal()] = getClient(m).request(toNettyMethod(m));
            }
        } else {
            this.methodSenders = null;
        }
    }

    private static boolean isRetry(Throwable e) {
        return e instanceof SocketException // Socket couldn't be created or access failed
                || isTimeout(e) // Connection timed out
                || e instanceof SSLPeerUnverifiedException // SSL Certificate was wrong
                || e instanceof AbortedException
                || AbortedException.isConnectionReset(e);
    }

    private static boolean isTimeout(Throwable e) {
        return e instanceof SocketTimeoutException
                || e instanceof ConnectTimeoutException
                || e instanceof ReadTimeoutException;
    }

    private static boolean isConnectionReset(Throwable e, Throwable cause) {
        return isConnectionReset(e) || isConnectionReset(cause);
    }

    private static boolean isConnectionReset(Throwable e) {
        return e instanceof AbortedException
                || AbortedException.isConnectionReset(e)
                // The NIO transport (always used on Windows) reports "Connection reset",
                // but reactor-netty only knows the "Connection reset by peer" of the native transports
                || (e instanceof SocketException && "Connection reset".equals(e.getMessage()));
    }

    // reactor-netty transparently repeats requests after a connection reset, regardless of the method.
    // For POST this could, for instance, send the same message twice, so we have to handle these ourselves.
    private HttpClient getClient(Method method) {
        return isIdempotent(method) ? configuredHttpClient : configuredHttpClient.disableRetry(true);
    }

    private static boolean isIdempotent(Method method) {
        return method != Method.POST;
    }

    private static boolean isSafeToRepeat(Method method, boolean handedOver, Throwable e, Throwable cause) {
        return isIdempotent(method) || !handedOver || isAbortedBeforeSend(e) || isAbortedBeforeSend(cause);
    }

    private static boolean isAbortedBeforeSend(Throwable e) {
        return e instanceof AbortedException && AbortedException.isConnectionReset(e);
    }

    private static boolean shouldRetry(int code) {
        if (code < RETRY_ERROR_CODES[0] || code > RETRY_ERROR_CODES[RETRY_ERROR_CODES.length - 1]) {
            return false;
        }
        for (int retryCode : RETRY_ERROR_CODES) {
            if (retryCode == code) {
                return true;
            }
        }
        return false;
    }

    private static String getContentType(RawHttpResponse response) {
        if (response == null || response.headers == null) {
            return "";
        }
        String type = response.headers.get(HttpHeaderNames.CONTENT_TYPE);
        return type == null ? "" : type.toLowerCase(Locale.ROOT);
    }

    public void setContextReady(boolean ready) {
        this.isContextReady = ready;
    }

    public void setContext() {
        if (!isContextReady) {
            return;
        }
        if (contextMap == null) {
            contextMap = api.getContextMap();
        }
        contextMap.forEach(MDC::put);
    }

    public JDAImpl getJDA() {
        return api;
    }

    public <T> void request(Request<T> apiRequest) {
        if (rateLimiter.isStopped()) {
            throw new RejectedExecutionException("The Requester has been stopped! No new requests can be requested!");
        }

        if (apiRequest.shouldQueue()) {
            rateLimiter.enqueue(new WorkTask(apiRequest));
        } else {
            ExecutorService eventPool = api.getEventPool();
            if (eventPool != null && !eventPool.isShutdown()) {
                eventPool.execute(() -> execute(new WorkTask(apiRequest), true));
            } else {
                execute(new WorkTask(apiRequest), true);
            }
        }
    }

    private Response execute(WorkTask task) {
        return execute(task, false);
    }

    private Response execute(WorkTask task, boolean handleOnRateLimit) {
        return execute(task, false, handleOnRateLimit);
    }

    private static HttpMethod toNettyMethod(Method method) {
        return switch (method) {
            case GET -> HttpMethod.GET;
            case POST -> HttpMethod.POST;
            case PATCH -> HttpMethod.PATCH;
            case PUT -> HttpMethod.PUT;
            case DELETE -> HttpMethod.DELETE;
            case HEAD -> HttpMethod.HEAD;
            case OPTIONS -> HttpMethod.OPTIONS;
        };
    }

    private Response execute(WorkTask task, boolean retried, boolean handleOnRatelimit) {
        Route.CompiledRoute route = task.getRoute();
        String url = route.toUrl(baseUrl);
        Request<?> apiRequest = task.request;

        Method method = apiRequest.getRoute().getMethod();

        RequestBody body = apiRequest.getBody();
        if (body == null && method.requiresRequestBody()) {
            body = EMPTY_BODY;
        }

        if (apiRequest.getRawBody() != null) {
            LOG.trace(
                    "Sending request on route {}/{} with body\n{}",
                    method,
                    apiRequest.getRoute().getCompiledRoute(),
                    apiRequest.getRawBody());
        }

        boolean mayBeProcessed = false;
        Set<String> rays = Collections.emptySet();
        RawHttpResponse lastRaw = null;
        ByteBuf bodyBuf = null;

        try {
            if (apiRequest.isSkipped()) {
                return null;
            }

            if (body != null) {
                RequestBody activeBody = body;
                boolean retained = false;
                if (apiRequest.getBody() != null) {
                    activeBody = apiRequest.retainBodyIfActive();
                    if (activeBody == null) {
                        return null;
                    }
                    retained = true;
                }
                try {
                    ByteBufAllocator allocator = this.api.getNettyConfig().getByteBufAllocator();
                    bodyBuf = activeBody.getByteBuf(allocator);
                } finally {
                    if (retained && activeBody instanceof ReferenceCounted refCounted) {
                        ReferenceCountUtil.safeRelease(refCounted);
                    }
                }
            }

            final RequestBody finalBody = body;
            final ByteBuf finalBodyBuf = bodyBuf;
            final HttpClient.RequestSender requestSender = methodSenders != null
                    ? methodSenders[method.ordinal()].uri(url)
                    : getClient(method).request(toNettyMethod(method)).uri(url);
            // Whether the last attempt might have reached discord, only relevant for non-idempotent requests
            final AtomicBoolean handedOver = new AtomicBoolean();
            final HttpClient.ResponseReceiver<?> receiver;
            if (finalBody == null && apiRequest.getHeaders() == null && customBuilder == null) {
                receiver = requestSender;
            } else {
                receiver = requestSender.send((req, out) -> {
                    handedOver.set(true);
                    if (apiRequest.getHeaders() != null) {
                        for (Entry<String, String> header :
                                apiRequest.getHeaders().entrySet()) {
                            req.header(header.getKey(), header.getValue());
                        }
                    }

                    if (customBuilder != null) {
                        try {
                            customBuilder.accept(req);
                        } catch (Exception e) {
                            LOG.error("Custom request builder caused exception", e);
                        }
                    }
                    if (finalBody != null && finalBodyBuf != null) {
                        String contentType = finalBody.contentTypeHeader();
                        if (contentType != null) {
                            req.header(HttpHeaderNames.CONTENT_TYPE, contentType);
                        }
                        req.header(HttpHeaderNames.CONTENT_LENGTH, Integer.toString(finalBodyBuf.readableBytes()));
                        return out.sendObject(finalBodyBuf.retainedDuplicate());
                    }
                    return out;
                });
            }

            LOG.trace("Executing request {} {}", route.getMethod(), url);
            int code = 0;
            for (int attempt = 0; attempt < 4; attempt++) {
                if (apiRequest.isSkipped()) {
                    if (lastRaw != null && lastRaw.byteBuf != null) {
                        if (lastRaw.byteBuf.refCnt() > 0) {
                            ReferenceCountUtil.safeRelease(lastRaw.byteBuf);
                        }
                        lastRaw = null;
                    }
                    return null;
                }

                // If previous attempt had a buffer and we are retrying, release it now before the next attempt
                if (lastRaw != null && lastRaw.byteBuf != null) {
                    if (lastRaw.byteBuf.refCnt() > 0) {
                        ReferenceCountUtil.safeRelease(lastRaw.byteBuf);
                    }
                    lastRaw = null;
                }

                handedOver.set(false);
                try {
                    Mono<RawHttpResponse> requestMono = receiver.responseSingle((httpRes, byteBufMono) -> {
                                int status = httpRes.status().code();
                                String message = httpRes.status().reasonPhrase();
                                HttpHeaders respHeaders = httpRes.responseHeaders();
                                return byteBufMono
                                        .defaultIfEmpty(Unpooled.EMPTY_BUFFER)
                                        .map(buf -> {
                                            ByteBuf retained = buf.isReadable() ? buf.retain() : Unpooled.EMPTY_BUFFER;
                                            return new RawHttpResponse(status, message, respHeaders, retained, url);
                                        });
                            })
                            .doOnDiscard(RawHttpResponse.class, raw -> ReferenceCountUtil.safeRelease(raw.byteBuf))
                            .doOnDiscard(ByteBuf.class, ReferenceCountUtil::safeRelease);
                    lastRaw = requestMono.block();
                } catch (Exception e) {
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    if (attempt < 3
                            && isConnectionReset(e, cause)
                            && isSafeToRepeat(method, handedOver.get(), e, cause)) {
                        LOG.debug(
                                "Connection reset/aborted while requesting {} -> {}... retrying (attempt {})",
                                apiRequest.getRoute().getMethod(),
                                url,
                                attempt + 1,
                                e);
                        continue;
                    }
                    // Any failure after sending could mean that discord already handled the request.
                    // Repeating it after a timeout is up to the user, see setRetryOnTimeout
                    mayBeProcessed =
                            !isTimeout(e) && !isTimeout(cause) && !isSafeToRepeat(method, handedOver.get(), e, cause);
                    throw e;
                }

                if (lastRaw == null) {
                    break;
                }

                code = lastRaw.code;
                String cfRay = lastRaw.headers.get(CF_RAY);
                if (cfRay != null) {
                    if (rays.isEmpty()) {
                        rays = Set.of(cfRay);
                    } else if (!rays.contains(cfRay)) {
                        if (rays.size() == 1) {
                            Set<String> multi = new LinkedHashSet<>(4);
                            multi.addAll(rays);
                            rays = multi;
                        }
                        rays.add(cfRay);
                    }
                }

                // Retry a few specific server errors that are related to server issues (stop if reached attempt 3)
                if (!shouldRetry(code) || attempt == 3) {
                    break;
                }

                LOG.debug(
                        "Requesting {} -> {} returned status {}... retrying (attempt {})",
                        apiRequest.getRoute().getMethod(),
                        url,
                        code,
                        attempt + 1);
                try {
                    Thread.sleep(500L << attempt);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }

            if (lastRaw == null) {
                return null;
            }

            LOG.trace("Finished Request {} {} with code {}", route.getMethod(), url, code);

            if (shouldRetry(code)) {
                // Epic failure from other end. Attempted 4 times.
                Response resp = toResponse(lastRaw, -1, rays);
                task.handleResponse(resp);
                return resp;
            }

            if (!rays.isEmpty()) {
                LOG.debug("Received response with following cf-rays: {}", rays);
            }

            if (handleOnRatelimit && code == 429) {
                long retryAfter = parseRetry(lastRaw);
                Response resp = toResponse(lastRaw, retryAfter, rays);
                task.handleResponse(resp);
                return resp;
            } else if (code != 429) {
                Response resp = toResponse(lastRaw, -1, rays);
                task.handleResponse(resp);
                return resp;
            } else if (getContentType(lastRaw).startsWith(HttpHeaderValues.APPLICATION_JSON.toString())) {
                // On 429, replace the retry-after header if its wrong (discord moment)
                // We just pick whichever is bigger between body and header
                long retryAfter = parseRetry(lastRaw);
                try {
                    long retryAfterBody = (long) Math.ceil(
                            DataObject.fromJson(lastRaw.byteBuf.slice(), false).getDouble("retry_after", 0) * 1000);
                    retryAfter = Math.max(retryAfter, retryAfterBody);
                    lastRaw.headers = lastRaw.headers.copy();
                    lastRaw.headers.set(HttpHeaderNames.RETRY_AFTER, Double.toString(retryAfter / 1000.0));
                } catch (Exception e) {
                    LOG.warn("Failed to parse retry-after response body", e);
                }
                return toResponse(lastRaw, retryAfter, rays);
            }

            return toResponse(lastRaw, -1, rays);
        } catch (Exception e) {
            if (lastRaw != null && lastRaw.byteBuf != null) {
                if (lastRaw.byteBuf.refCnt() > 0) {
                    ReferenceCountUtil.safeRelease(lastRaw.byteBuf);
                }
                lastRaw = null;
            }
            if (bodyBuf != null) {
                if (bodyBuf.refCnt() > 0) {
                    ReferenceCountUtil.safeRelease(bodyBuf);
                }
                bodyBuf = null;
            }
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof UnknownHostException) {
                LOG.error("DNS resolution failed: {}", cause.getMessage());
                task.handleResponse((Exception) cause, rays);
                return null;
            }
            if (retryOnTimeout && !retried && !mayBeProcessed && (isRetry(e) || isRetry(cause))) {
                return execute(task, true, handleOnRatelimit);
            }
            if (cause instanceof IOException || isConnectionReset(e, cause)) {
                LOG.error("There was an I/O error while executing a REST request: {}", cause.getMessage());
                task.handleResponse(cause instanceof Exception ? (Exception) cause : e, rays);
                return null;
            }
            LOG.error("There was an unexpected error while executing a REST request", e);
            task.handleResponse(e, rays);
            return null;
        } finally {
            if (bodyBuf != null) {
                if (bodyBuf.refCnt() > 0) {
                    ReferenceCountUtil.safeRelease(bodyBuf);
                }
                bodyBuf = null;
            }
        }
    }

    private Response toResponse(RawHttpResponse raw, long retryAfter, Set<String> cfRays) {
        if (raw == null) {
            return null;
        }
        return new Response(raw.code, raw.message, retryAfter, raw.byteBuf, raw.headers, raw.url, cfRays);
    }

    public HttpClient getHttpClient() {
        return this.httpClient;
    }

    public String getUserAgent() {
        return this.userAgent;
    }

    public RestRateLimiter getRateLimiter() {
        return rateLimiter;
    }

    public void setRetryOnTimeout(boolean retryOnTimeout) {
        this.retryOnTimeout = retryOnTimeout;
    }

    public void stop(boolean shutdown, Runnable callback) {
        rateLimiter.stop(shutdown, callback);
    }

    private long parseRetry(RawHttpResponse response) {
        if (response == null || response.headers == null) {
            return 0;
        }
        String retryAfter = response.headers.get(HttpHeaderNames.RETRY_AFTER);
        if (retryAfter == null) {
            return 0;
        }
        try {
            double seconds = Double.parseDouble(retryAfter.trim());
            if (!Double.isFinite(seconds) || seconds <= 0.0) {
                return 0;
            }
            return (long) Math.ceil(seconds * 1000.0);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static class RawHttpResponse {
        final int code;
        final String message;
        HttpHeaders headers;
        final ByteBuf byteBuf;
        final String url;

        RawHttpResponse(int code, String message, HttpHeaders headers, ByteBuf byteBuf, String url) {
            this.code = code;
            this.message = message;
            this.headers = headers;
            this.byteBuf = byteBuf;
            this.url = url;
        }
    }

    private class WorkTask implements RestRateLimiter.Work {
        private final Request<?> request;
        private boolean done;

        private WorkTask(Request<?> request) {
            this.request = request;
        }

        @Nonnull
        @Override
        public Route.CompiledRoute getRoute() {
            return request.getRoute();
        }

        @Nonnull
        @Override
        public JDA getJDA() {
            return request.getJDA();
        }

        @Nullable
        @Override
        public Response execute() {
            return Requester.this.execute(this);
        }

        @Override
        public boolean isSkipped() {
            return request.isSkipped();
        }

        @Override
        public boolean isDone() {
            return isSkipped() || done;
        }

        @Override
        public boolean isPriority() {
            return request.isPriority();
        }

        @Override
        public boolean isCancelled() {
            return request.isCancelled();
        }

        @Override
        public void cancel() {
            request.cancel();
        }

        private void handleResponse(Response response) {
            done = true;
            request.handleResponse(response);
        }

        private void handleResponse(Exception error, Set<String> rays) {
            done = true;
            request.handleResponse(new Response(error, rays));
        }
    }
}
