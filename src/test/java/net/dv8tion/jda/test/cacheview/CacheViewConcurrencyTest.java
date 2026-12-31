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

package net.dv8tion.jda.test.cacheview;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.dv8tion.jda.api.entities.ISnowflake;
import net.dv8tion.jda.internal.utils.UnlockHook;
import net.dv8tion.jda.internal.utils.cache.SnowflakeCacheViewImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CacheViewConcurrencyTest {
    private static final int READERS = 4;
    private static final int PERMANENT = 200;

    private static final class Element implements ISnowflake {
        private final long id;
        // Not final on purpose, readers must never see an element before it is fully constructed
        private long check;

        Element(long id) {
            this.id = id;
            this.check = ~id;
        }

        @Override
        public long getIdLong() {
            return id;
        }
    }

    private static SnowflakeCacheViewImpl<Element> createView(int capacity) {
        return new SnowflakeCacheViewImpl<>(Element.class, null, capacity);
    }

    private static void put(SnowflakeCacheViewImpl<Element> view, long id) {
        try (UnlockHook hook = view.writeLock()) {
            view.getMap().put(id, new Element(id));
        }
    }

    private static long permanentId(int i) {
        // Id 0 uses a separate slot in the map
        return i == 0 ? 0L : i * 7919L;
    }

    private static long temporaryId(int i) {
        return -1L - i;
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void readersNeverSeeWrongOrMissingElements() throws Exception {
        SnowflakeCacheViewImpl<Element> view = createView(2);
        for (int i = 0; i < PERMANENT; i++) {
            put(view, permanentId(i));
        }

        AtomicBoolean running = new AtomicBoolean(true);
        AtomicLong hits = new AtomicLong();
        CountDownLatch started = new CountDownLatch(READERS);
        ExecutorService pool = Executors.newFixedThreadPool(READERS);
        try {
            List<Future<?>> readers = new ArrayList<>();
            for (int r = 0; r < READERS; r++) {
                int seed = r;
                readers.add(pool.submit(() -> {
                    Random random = new Random(seed);
                    long found = 0;
                    started.countDown();
                    while (running.get()) {
                        long permanent = permanentId(random.nextInt(PERMANENT));
                        verify(view.get(permanent), permanent, true);
                        long temporary = temporaryId(random.nextInt(4096));
                        found += verify(view.get(temporary), temporary, false);
                    }
                    hits.addAndGet(found);
                }));
            }
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();

            Random random = new Random(42);
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime() < end) {
                // Grows the map several times, then removes most of it again, which moves entries and trims the arrays
                int size = 1 + random.nextInt(4096);
                for (int i = 0; i < size; i++) {
                    put(view, temporaryId(i));
                }
                if (random.nextBoolean()) {
                    try (UnlockHook hook = view.writeLock()) {
                        for (int i = 0; i < size; i++) {
                            view.remove(temporaryId(i));
                        }
                    }
                } else {
                    for (int i = 0; i < size; i++) {
                        view.remove(temporaryId(i));
                    }
                }
            }
            running.set(false);
            for (Future<?> reader : readers) {
                reader.get(10, TimeUnit.SECONDS);
            }
        } finally {
            running.set(false);
            pool.shutdownNow();
        }

        assertThat(hits.get()).isPositive();
        assertThat(view.size()).isEqualTo(PERMANENT);
        assertThat(view.sizeFast()).isEqualTo(PERMANENT);
    }

    private static int verify(Element element, long id, boolean required) {
        if (element == null) {
            if (required) {
                throw new AssertionError("Missing element " + id);
            }
            return 0;
        }
        if (element.id != id || element.check != ~id) {
            throw new AssertionError("Expected " + id + " but got " + element.id + " with check " + element.check);
        }
        return 1;
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void readersSeeClearAndReplacementAtomically() throws Exception {
        SnowflakeCacheViewImpl<Element> view = createView(2);
        put(view, 1L);
        AtomicBoolean running = new AtomicBoolean(true);
        ExecutorService pool = Executors.newFixedThreadPool(READERS);
        try {
            List<Future<?>> readers = new ArrayList<>();
            for (int r = 0; r < READERS; r++) {
                readers.add(pool.submit(() -> {
                    while (running.get()) {
                        verify(view.get(1L), 1L, true);
                    }
                }));
            }
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (System.nanoTime() < end) {
                // Nested locks must not expose the state in between
                try (UnlockHook hook = view.writeLock()) {
                    for (int i = 2; i < 300; i++) {
                        view.getMap().put(i, new Element(i));
                    }
                    view.clear();
                    put(view, 1L);
                }
            }
            running.set(false);
            for (Future<?> reader : readers) {
                reader.get(10, TimeUnit.SECONDS);
            }
        } finally {
            running.set(false);
            pool.shutdownNow();
        }
    }

    @Test
    void readsWaitForTheWriterAndWriterSeesItsOwnChanges() throws Exception {
        SnowflakeCacheViewImpl<Element> view = createView(16);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Element> read;
            try (UnlockHook hook = view.writeLock()) {
                view.getMap().put(5L, new Element(5L));
                assertThat(view.get(5L)).isNotNull();
                read = pool.submit(() -> view.get(5L));
                assertThatThrownBy(() -> read.get(100, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
            }
            assertThat(read.get(10, TimeUnit.SECONDS)).isNotNull();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void lookupMatchesLockedMap() {
        for (int capacity : new int[] {0, 1, 2, 16}) {
            SnowflakeCacheViewImpl<Element> view = createView(capacity);
            assertThat(view.get(0L)).isNull();
            assertThat(view.get(1L)).isNull();
            Random random = new Random(capacity);
            for (int i = 0; i < 5000; i++) {
                long id = random.nextInt(1000);
                if (random.nextInt(3) == 0) {
                    view.remove(id);
                } else {
                    put(view, id);
                }
                long other = random.nextInt(1000);
                Element expected;
                try (UnlockHook hook = view.writeLock()) {
                    expected = view.getMap().get(other);
                }
                assertThat(view.get(other)).isSameAs(expected);
            }
            view.clear();
            for (int i = 0; i < 1000; i++) {
                assertThat(view.get(i)).isNull();
            }
        }
    }

    @Test
    void cachedListIsOnlyDroppedWhenSomethingChanged() {
        SnowflakeCacheViewImpl<Element> view = createView(16);
        put(view, 1L);
        put(view, 2L);
        List<Element> list = view.asList();

        assertThat(view.remove(3L)).isNull();
        assertThat(view.asList()).isSameAs(list);

        assertThat(view.remove(2L)).isNotNull();
        assertThat(view.asList()).hasSize(1).isNotSameAs(list);
    }

    @Test
    void removeCachedIdsWalksEitherSide() {
        SnowflakeCacheViewImpl<Element> view = createView(16);
        for (int i = 0; i < 10; i++) {
            put(view, i);
        }
        LongSet few = new LongOpenHashSet(new long[] {0, 3, 50});
        view.removeCachedIds(few);
        assertThat(few).containsExactly(50L);

        LongSet many = new LongOpenHashSet();
        for (int i = 5; i < 100; i++) {
            many.add(i);
        }
        view.removeCachedIds(many);
        assertThat(many).hasSize(90).doesNotContain(5L, 9L).contains(10L, 99L);
        assertThat(view.size()).isEqualTo(10);
    }
}
