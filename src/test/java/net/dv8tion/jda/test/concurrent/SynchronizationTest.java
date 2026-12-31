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

package net.dv8tion.jda.test.concurrent;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.dv8tion.jda.api.GatewayEncoding;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.audio.hooks.ConnectionListener;
import net.dv8tion.jda.api.audio.hooks.ConnectionStatus;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.channel.Channel;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.managers.AudioManager;
import net.dv8tion.jda.api.utils.Compression;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import net.dv8tion.jda.api.utils.SessionController;
import net.dv8tion.jda.api.utils.cache.LRUMemberCachePolicy;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.audio.ConnectionRequest;
import net.dv8tion.jda.internal.audio.ConnectionStage;
import net.dv8tion.jda.internal.entities.GuildImpl;
import net.dv8tion.jda.internal.handle.EventCache;
import net.dv8tion.jda.internal.handle.SocketHandler;
import net.dv8tion.jda.internal.requests.MemberChunkManager;
import net.dv8tion.jda.internal.requests.WebSocketClient;
import net.dv8tion.jda.internal.utils.AppendOnlyList;
import net.dv8tion.jda.internal.utils.CopyOnWriteLong2ObjectMap;
import net.dv8tion.jda.internal.utils.ReadyGate;
import net.dv8tion.jda.internal.utils.UnlockHook;
import net.dv8tion.jda.internal.utils.cache.ChannelCacheViewImpl;
import net.dv8tion.jda.internal.utils.cache.ShardCacheViewImpl;
import net.dv8tion.jda.test.IntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies that callbacks run without holding internal locks and that lock-free reads are consistent.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class SynchronizationTest extends IntegrationTest {
    private final ExecutorService pool = Executors.newCachedThreadPool();

    @AfterEach
    void stopPool() {
        pool.shutdownNow();
    }

    // Fails if the task needs a lock that is held by the calling thread
    private <T> T onOtherThread(Callable<T> task) {
        try {
            return pool.submit(task).get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("Other thread was blocked", e);
        }
    }

    private static class TestHandler extends SocketHandler {
        private final CyclicBarrier barrier;
        private final List<Long> responses = new ArrayList<>();

        TestHandler(JDAImpl api, CyclicBarrier barrier) {
            super(api);
            this.barrier = barrier;
        }

        @Override
        protected Long handleInternally(DataObject content, long responseNumber, DataObject allContent) {
            try {
                barrier.await(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError("Handler was not called by both threads at once", e);
            }
            synchronized (responses) {
                responses.add(responseNumber);
            }
            return null;
        }
    }

    @Test
    void eventCacheReplaysWithoutHoldingItsLock() {
        EventCache cache = new EventCache();
        AtomicInteger replayed = new AtomicInteger();
        cache.cache(EventCache.Type.CHANNEL, 1L, 1L, DataObject.empty(), (response, event) -> {
            onOtherThread(() -> {
                cache.cache(EventCache.Type.CHANNEL, 2L, 2L, DataObject.empty(), (r, e) -> replayed.incrementAndGet());
                return null;
            });
            replayed.incrementAndGet();
        });

        cache.playbackCache(EventCache.Type.CHANNEL, 1L);
        assertThat(replayed).hasValue(1);
        cache.playbackCache(EventCache.Type.CHANNEL, 1L);
        assertThat(replayed).hasValue(1);
        cache.playbackCache(EventCache.Type.CHANNEL, 2L);
        assertThat(replayed).hasValue(2);
    }

    @Test
    void handlersCanBeUsedByMultipleThreads() throws Exception {
        TestHandler handler = new TestHandler(jda, new CyclicBarrier(2));
        DataObject event = DataObject.empty().put("d", DataObject.empty());
        Future<?> other = pool.submit(() -> handler.handle(1L, event));
        handler.handle(2L, event);
        other.get(5, TimeUnit.SECONDS);
        assertThat(handler.responses).containsExactlyInAnyOrder(1L, 2L);
    }

    @Test
    void memberChunksAreHandledWithoutHoldingTheLock() {
        WebSocketClient client = mock(WebSocketClient.class);
        when(client.getJDA()).thenReturn(jda);
        when(jda.getGatewayPool()).thenReturn(scheduledExecutorService);
        GuildImpl guild = mock(GuildImpl.class);
        when(guild.getId()).thenReturn("1");
        when(guild.getJDA()).thenReturn(jda);

        MemberChunkManager manager = new MemberChunkManager(client);
        List<Boolean> chunks = new ArrayList<>();
        MemberChunkManager.ChunkRequest request = manager.chunkGuild(guild, "", 1, (last, members) -> {
            onOtherThread(() -> manager.chunkGuild(guild, "", 1, (l, m) -> {}));
            chunks.add(last);
        });
        AtomicBoolean completed = new AtomicBoolean();
        request.thenRun(() -> {
            onOtherThread(() -> manager.chunkGuild(guild, "", 1, (l, m) -> {}));
            completed.set(true);
        });

        assertThat(manager.handleChunk(1L, chunk(request.getNonce(), 0, 2))).isTrue();
        assertThat(completed).isFalse();
        assertThat(manager.handleChunk(1L, chunk(request.getNonce(), 1, 2))).isTrue();
        assertThat(completed).isTrue();
        assertThat(manager.handleChunk(1L, chunk(request.getNonce(), 1, 2))).isFalse();
        assertThat(chunks).containsExactly(false, true);
    }

    private static DataObject chunk(String nonce, int index, int count) {
        return DataObject.empty()
                .put("nonce", nonce)
                .put("chunk_index", index)
                .put("chunk_count", count)
                .put("members", DataArray.empty());
    }

    private static class TestClient extends WebSocketClient {
        TestClient(JDAImpl api) {
            super(api, Compression.NONE, 0, GatewayEncoding.JSON);
            this.sessionId = "session";
        }

        ConnectionRequest next() {
            return getNextAudioConnectRequest();
        }

        ConnectionRequest queued(long guildId) {
            synchronized (queuedAudioConnections) {
                return queuedAudioConnections.get(guildId);
            }
        }
    }

    private TestClient createClient() {
        when(jda.getSessionController()).thenReturn(mock(SessionController.class));
        when(jda.getGatewayPool()).thenReturn(scheduledExecutorService);
        return new TestClient(jda);
    }

    @Test
    void audioRequestsAreCheckedWithoutHoldingTheLock() throws Exception {
        TestClient client = createClient();
        List<ConnectionStatus> statuses = new ArrayList<>();
        ConnectionListener listener = mock(ConnectionListener.class);
        doAnswer(call -> {
                    onOtherThread(() -> client.removeAudioConnection(99L));
                    return statuses.add(call.getArgument(0));
                })
                .when(listener)
                .onStatusChange(any());

        VoiceChannel deleted = audioChannel(1L, listener);
        VoiceChannel forbidden = audioChannel(2L, listener);
        when(forbidden.getGuild().getGuildChannelById(anyLong())).thenReturn(forbidden);
        VoiceChannel allowed = audioChannel(3L, listener);
        when(allowed.getGuild().getGuildChannelById(anyLong())).thenReturn(allowed);
        SelfMember self = allowed.getGuild().getSelfMember();
        when(self.hasPermission(allowed, Permission.VOICE_CONNECT)).thenReturn(true);

        client.queueAudioConnect(deleted);
        client.queueAudioConnect(forbidden);
        client.queueAudioConnect(allowed);
        Thread.sleep(5);

        assertThat(client.next()).isSameAs(client.queued(3L)).isNotNull();
        assertThat(client.queued(1L)).isNull();
        assertThat(client.queued(2L)).isNull();
        assertThat(statuses)
                .containsExactlyInAnyOrder(
                        ConnectionStatus.DISCONNECTED_CHANNEL_DELETED, ConnectionStatus.DISCONNECTED_LOST_PERMISSION);
    }

    @Test
    void changedAudioRequestIsNotRemovedByAnOutdatedCheck() throws Exception {
        TestClient client = createClient();
        List<ConnectionStatus> statuses = new ArrayList<>();
        ConnectionListener listener = mock(ConnectionListener.class);
        doAnswer(call -> statuses.add(call.getArgument(0))).when(listener).onStatusChange(any());

        VoiceChannel channel = audioChannel(1L, listener);
        Guild guild = channel.getGuild();
        when(guild.getGuildChannelById(anyLong())).thenAnswer(call -> {
            onOtherThread(() -> {
                client.queueAudioDisconnect(guild);
                return null;
            });
            return null;
        });

        client.queueAudioConnect(channel);
        Thread.sleep(5);
        assertThat(client.next()).isNull();
        assertThat(client.queued(1L).getStage()).isEqualTo(ConnectionStage.DISCONNECT);
        assertThat(statuses).isEmpty();
    }

    private VoiceChannel audioChannel(long id, ConnectionListener listener) {
        Guild guild = mock(Guild.class);
        when(guild.getIdLong()).thenReturn(id);
        when(guild.getSelfMember()).thenReturn(mock(SelfMember.class));
        AudioManager manager = mock(AudioManager.class);
        when(manager.getConnectionListener()).thenReturn(listener);
        when(guild.getAudioManager()).thenReturn(manager);
        when(jda.getGuildById(id)).thenReturn(guild);
        VoiceChannel channel = mock(VoiceChannel.class);
        when(channel.getGuild()).thenReturn(guild);
        when(channel.getIdLong()).thenReturn(id);
        return channel;
    }

    @Test
    void readyGateKeepsTheOrderOfCallbacks() {
        ReadyGate gate = new ReadyGate();
        List<Integer> order = new ArrayList<>();
        gate.onReady(() -> {
            // Another thread has to wait for the pending callbacks, but must not be blocked
            onOtherThread(() -> {
                gate.onReady(() -> order.add(4));
                return null;
            });
            // The same thread can't wait for itself
            gate.onReady(() -> order.add(1));
            order.add(2);
        });
        gate.onReady(() -> order.add(3));

        gate.open();
        assertThat(order).containsExactly(1, 2, 3, 4);
        assertThat(gate.isReady()).isTrue();
        gate.onReady(() -> order.add(5));
        assertThat(order).endsWith(5);
        assertThat(gate.fail(new IllegalStateException())).isZero();
        assertThat(gate.getFailure()).isNull();
    }

    @Test
    void readyGateRunsAllCallbacksOnErrorAndFailure() {
        ReadyGate gate = new ReadyGate();
        List<Integer> order = new ArrayList<>();
        gate.onReady(() -> {
            throw new IllegalStateException("test");
        });
        gate.onReady(() -> order.add(1));
        assertThatThrownBy(gate::open).isInstanceOf(IllegalStateException.class).hasMessage("test");
        assertThat(order).containsExactly(1);
        assertThat(gate.isReady()).isTrue();

        ReadyGate failed = new ReadyGate();
        failed.onReady(() -> order.add(2));
        assertThat(failed.fail(new IllegalStateException())).isEqualTo(1);
        assertThat(failed.fail(new IllegalStateException())).isZero();
        failed.onReady(() -> order.add(3));
        assertThat(order).containsExactly(1, 2, 3);
        // An acknowledgement can still arrive after the timeout
        failed.open();
        assertThat(failed.isReady()).isTrue();
    }

    @Test
    void copyOnWriteMapReadsAreSnapshots() {
        CopyOnWriteLong2ObjectMap<String> map = new CopyOnWriteLong2ObjectMap<>();
        assertThat(map).isEmpty();
        assertThat(map.put(1L, "a")).isNull();
        Long2ObjectMap<String> snapshot = map.snapshot();
        Iterator<String> iterator = map.values().iterator();
        assertThat(map.put(1L, "b")).isEqualTo("a");
        assertThat(map.put(0L, "c")).isNull();
        assertThat(snapshot).hasSize(1).containsEntry(1L, "a");
        assertThat(iterator).toIterable().containsExactly("a");
        assertThat(map).hasSize(2).containsEntry(1L, "b").containsEntry(0L, "c");
        assertThat(map.remove(5L)).isNull();
        assertThat(map.remove(1L)).isEqualTo("b");
        map.putAll(java.util.Map.of(7L, "x", 8L, "y"));
        assertThat(map.keySet()).containsExactlyInAnyOrder(0L, 7L, 8L);
        map.clear();
        assertThat(map).isEmpty();
    }

    @Test
    void appendOnlyListIteratesSnapshots() throws Exception {
        AppendOnlyList<Integer> list = new AppendOnlyList<>();
        list.addAll(List.of(0, 1, 2));
        Iterator<Integer> iterator = list.iterator();
        List<Integer> tail = list.subList(1, 3);
        list.add(3);
        assertThat(iterator).toIterable().containsExactly(0, 1, 2);
        assertThat(tail).containsExactly(1, 2);
        assertThat(list).isEqualTo(List.of(0, 1, 2, 3));
        assertThatThrownBy(() -> list.get(4)).isInstanceOf(IndexOutOfBoundsException.class);

        Future<?> writer = pool.submit(() -> {
            for (int i = 4; i < 200_000; i += 2) {
                list.addAll(List.of(i, i + 1));
            }
        });
        while (!writer.isDone()) {
            int size = list.size();
            assertThat(list.get(size - 1)).isEqualTo(size - 1);
        }
        writer.get();
        assertThat(list).hasSize(200_000);
    }

    @SuppressWarnings("ReferenceEquality")
    private static Channel channel(ChannelType type, long id) {
        return (Channel) Proxy.newProxyInstance(
                SynchronizationTest.class.getClassLoader(),
                new Class<?>[] {type.getInterface()},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getType" -> type;
                    case "getIdLong" -> id;
                    case "hashCode" -> Long.hashCode(id);
                    case "equals" -> proxy == args[0];
                    case "toString" -> type + ":" + id;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    @Test
    void channelLookupsAreConsistentWithConcurrentWrites() throws Exception {
        ChannelCacheViewImpl<Channel> view = new ChannelCacheViewImpl<>(Channel.class);
        int permanent = 100;
        for (int i = 0; i < permanent; i++) {
            // Id 0 uses a separate slot in the map
            view.put(channel(i % 2 == 0 ? ChannelType.TEXT : ChannelType.VOICE, i));
        }
        List<Channel> temporary = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            temporary.add(channel(i % 2 == 0 ? ChannelType.TEXT : ChannelType.GUILD_PRIVATE_THREAD, 1000L + i));
        }

        AtomicBoolean running = new AtomicBoolean(true);
        AtomicLong hits = new AtomicLong();
        List<Future<?>> readers = new ArrayList<>();
        for (int r = 0; r < 3; r++) {
            int seed = r;
            readers.add(pool.submit(() -> {
                Random random = new Random(seed);
                long found = 0;
                while (running.get()) {
                    long id = random.nextInt(permanent);
                    ChannelType type = id % 2 == 0 ? ChannelType.TEXT : ChannelType.VOICE;
                    checkId(view.getElementById(id), id);
                    checkId(view.getElementById(type, id), id);
                    if (type == ChannelType.TEXT) {
                        checkId(view.ofType(TextChannel.class).getElementById(id), id);
                    }
                    if (view.getElementById(type == ChannelType.TEXT ? ChannelType.VOICE : ChannelType.TEXT, id)
                            != null) {
                        throw new AssertionError("Wrong type for " + id);
                    }
                    long size = view.size();
                    if (size < permanent || size > permanent + temporary.size() || view.isEmpty()) {
                        throw new AssertionError("Wrong size " + size);
                    }
                    long other = 1000L + random.nextInt(temporary.size());
                    Channel channel = view.getElementById(other);
                    if (channel != null) {
                        checkId(channel, other);
                        found++;
                    }
                }
                hits.addAndGet(found);
            }));
        }

        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < end) {
            temporary.forEach(view::put);
            temporary.forEach(view::remove);
        }
        running.set(false);
        for (Future<?> reader : readers) {
            reader.get(10, TimeUnit.SECONDS);
        }
        assertThat(hits.get()).isPositive();
        assertThat(view.size()).isEqualTo(permanent);
        assertThat(view.ofType(ThreadChannel.class).isEmpty()).isTrue();
        assertThat(view.ofType(TextChannel.class).size()).isEqualTo(permanent / 2);
        view.clear();
        assertThat(view.isEmpty()).isTrue();
        assertThat(view.getElementById(1L)).isNull();
    }

    private static void checkId(Channel channel, long id) {
        if (channel == null || channel.getIdLong() != id) {
            throw new AssertionError("Expected " + id + " but got " + channel);
        }
    }

    @Test
    void shardLookupsDoNotWaitForWriters() {
        ShardCacheViewImpl view = new ShardCacheViewImpl(2);
        JDA first = mock(JDA.class);
        JDA second = mock(JDA.class);
        try (UnlockHook hook = view.writeLock()) {
            view.getMap().put(0, first);
        }
        try (UnlockHook hook = view.writeLock()) {
            view.getMap().put(1, second);
            assertThat(view.getElementById(1)).isSameAs(second);
            assertThat(view.size()).isEqualTo(2);
            assertThat(onOtherThread(view::size)).isEqualTo(1);
            assertThat(onOtherThread(() -> view.getElementById(0))).isSameAs(first);
        }
        assertThat(onOtherThread(view::asList)).containsExactlyInAnyOrder(first, second);
        assertThat(view.asSet()).containsExactlyInAnyOrder(first, second);
        assertThat(view.keySet()).containsExactlyInAnyOrder(0, 1);
        assertThat(view.remove(0)).isSameAs(first);
        assertThat(view.asList()).containsExactly(second);
        view.clear();
        assertThat(view.isEmpty()).isTrue();
    }

    @Test
    void lruPolicyUnloadsWithoutHoldingItsLock() {
        List<Long> unloaded = new ArrayList<>();
        LRUMemberCachePolicy policy = MemberCachePolicy.lru(2);
        Guild guild = mock(Guild.class);
        doAnswer(call -> {
                    assertThat(Thread.holdsLock(policy)).isFalse();
                    return unloaded.add(call.getArgument(0));
                })
                .when(guild)
                .unloadMember(anyLong());
        policy.unloadUnless(member -> {
            assertThat(Thread.holdsLock(policy)).isFalse();
            return member.getIdLong() == 1L;
        });

        for (long id = 1; id <= 4; id++) {
            Member member = mock(Member.class);
            when(member.getIdLong()).thenReturn(id);
            when(member.getGuild()).thenReturn(guild);
            assertThat(policy.cacheMember(member)).isTrue();
        }
        assertThat(unloaded).containsExactly(2L);
    }
}
