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

package net.dv8tion.jda.test.requests;

import io.netty.handler.codec.http.HttpMethod;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.requests.RestConfig;
import net.dv8tion.jda.api.requests.RestRateLimiter;
import net.dv8tion.jda.api.requests.RestRateLimiter.GlobalRateLimit;
import net.dv8tion.jda.api.requests.RestRateLimiter.RateLimitConfig;
import net.dv8tion.jda.api.requests.Route;
import net.dv8tion.jda.api.requests.SequentialRestRateLimiter;
import net.dv8tion.jda.api.utils.NettyConfig;
import net.dv8tion.jda.api.utils.SocketTransport;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.requests.Requester;
import net.dv8tion.jda.internal.requests.RestActionImpl;
import net.dv8tion.jda.internal.utils.config.AuthorizationConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@Timeout(30)
class RequestRecoveryTest {
    private ScheduledExecutorService scheduler;
    private ExecutorService elastic;

    @BeforeEach
    void setup() {
        scheduler = Executors.newScheduledThreadPool(2);
        elastic = Executors.newVirtualThreadPerTaskExecutor();
    }

    @AfterEach
    void teardown() {
        scheduler.shutdownNow();
        elastic.shutdownNow();
    }

    private static RestRateLimiter.Work createWork(Runnable task) {
        AtomicInteger state = new AtomicInteger();
        RestRateLimiter.Work work = mock(RestRateLimiter.Work.class);
        when(work.getRoute()).thenReturn(Route.Self.GET_SELF.compile());
        when(work.getJDA()).thenReturn(mock(JDA.class));
        when(work.isDone()).thenAnswer(inv -> state.get() != 0);
        when(work.execute()).thenAnswer(inv -> {
            state.set(1);
            task.run();
            return null;
        });
        return work;
    }

    @Test
    void bucketKeepsWorkingAfterError() throws Exception {
        RestRateLimiter limiter =
                new SequentialRestRateLimiter(new RateLimitConfig(scheduler, elastic, GlobalRateLimit.create(), true));
        CountDownLatch thrown = new CountDownLatch(1);
        CountDownLatch executed = new CountDownLatch(1);

        limiter.enqueue(createWork(() -> {
            thrown.countDown();
            throw new StackOverflowError("Simulated");
        }));
        assertThat(thrown.await(5, TimeUnit.SECONDS)).isTrue();
        limiter.enqueue(createWork(executed::countDown));
        assertThat(executed.await(5, TimeUnit.SECONDS)).isTrue();
    }

    /** Reads the request completely, then resets the first connections without any response. */
    private static final class ResettingServer implements AutoCloseable {
        final ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        final List<String> requests = new CopyOnWriteArrayList<>();
        final int resets;

        ResettingServer(int resets) throws IOException {
            this.resets = resets;
            Thread.ofVirtual().start(this::accept);
        }

        private void accept() {
            while (!socket.isClosed()) {
                try (Socket client = socket.accept()) {
                    byte[] buffer = new byte[8192];
                    StringBuilder request = new StringBuilder();
                    while (!isComplete(request)) {
                        int read = client.getInputStream().read(buffer);
                        if (read < 0) {
                            break;
                        }
                        request.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
                    }
                    requests.add(request.toString());
                    if (requests.size() <= resets) {
                        client.setSoLinger(true, 0);
                    } else {
                        client.getOutputStream()
                                .write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                                                + "Content-Length: 2\r\nConnection: close\r\n\r\n{}")
                                        .getBytes(StandardCharsets.UTF_8));
                    }
                } catch (IOException ignored) {
                    // Expected when closing
                }
            }
        }

        private static boolean isComplete(CharSequence request) {
            String text = request.toString();
            int end = text.indexOf("\r\n\r\n");
            return end >= 0 && (text.startsWith("GET") || text.length() > end + 4);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private void withServer(int resets, Route.CompiledRoute route, DataObject body, boolean succeeds, int requests)
            throws Exception {
        withServer(new NettyConfig(), resets, route, body, succeeds, requests);
    }

    private void withServer(
            NettyConfig transportConfig,
            int resets,
            Route.CompiledRoute route,
            DataObject body,
            boolean succeeds,
            int requests)
            throws Exception {
        try (NettyConfig nettyConfig = transportConfig;
                ResettingServer server = new ResettingServer(resets)) {
            JDAImpl jda = mock(JDAImpl.class);
            when(jda.getHttpClient()).thenReturn(nettyConfig.getHttpClient());
            when(jda.getNettyConfig()).thenReturn(nettyConfig);
            when(jda.getCallbackPool()).thenReturn(scheduler);
            RestConfig config =
                    new RestConfig().setBaseUrl("http://127.0.0.1:" + server.socket.getLocalPort() + "/api/");
            RestRateLimiter limiter = new SequentialRestRateLimiter(
                    new RateLimitConfig(scheduler, elastic, GlobalRateLimit.create(), true));
            Requester requester = new Requester(jda, new AuthorizationConfig("test"), config, limiter);
            requester.setRetryOnTimeout(true);
            when(jda.getRequester()).thenReturn(requester);

            var future = new RestActionImpl<DataObject>(jda, route, body, (response, request) -> response.getObject())
                    .submit();
            if (succeeds) {
                assertThat(future.get(20, TimeUnit.SECONDS)).isNotNull();
            } else {
                assertThatThrownBy(() -> future.get(20, TimeUnit.SECONDS)).isNotNull();
                assertThat(future.isDone()).isTrue();
            }
            assertThat(server.requests).hasSize(requests);
            assertThat(server.requests).allMatch(r -> r.contains(" HTTP/1.1\r\n"));
            assertThat(server.requests.get(0))
                    .startsWith(
                            route.getMethod() == net.dv8tion.jda.api.requests.Method.GET
                                    ? HttpMethod.GET.name()
                                    : HttpMethod.POST.name());
        }
    }

    @Test
    void postIsNotRepeatedAfterReset() throws Exception {
        withServer(
                1,
                Route.Messages.SEND_MESSAGE.compile("123"),
                DataObject.empty().put("content", "hi"),
                false,
                1);
    }

    // The NIO transport reports a reset with a different message than the native transports
    @Test
    void postIsNotRepeatedAfterResetWithNio() throws Exception {
        withServer(
                new NettyConfig(
                        null, SocketTransport.NIO, true, 1, 1, 10000, 1 << 20, 1 << 16, null, null, null, null, null),
                1,
                Route.Messages.SEND_MESSAGE.compile("123"),
                DataObject.empty().put("content", "hi"),
                false,
                1);
    }

    @Test
    void postIsSentOnce() throws Exception {
        withServer(
                0,
                Route.Messages.SEND_MESSAGE.compile("123"),
                DataObject.empty().put("content", "hi"),
                true,
                1);
    }

    @Test
    void getIsRepeatedAfterReset() throws Exception {
        withServer(1, Route.Self.GET_SELF.compile(), null, true, 2);
    }
}
