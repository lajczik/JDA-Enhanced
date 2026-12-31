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

package net.dv8tion.jda.internal.utils.cache;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.utils.ClosableIterator;
import net.dv8tion.jda.api.utils.LockIterator;
import net.dv8tion.jda.api.utils.MiscUtil;
import net.dv8tion.jda.api.utils.cache.CacheView;
import net.dv8tion.jda.api.utils.cache.ShardCacheView;
import net.dv8tion.jda.internal.utils.ChainedClosableIterator;
import net.dv8tion.jda.internal.utils.Checks;
import net.dv8tion.jda.internal.utils.Helpers;
import net.dv8tion.jda.internal.utils.UnlockHook;

import java.util.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import javax.annotation.Nonnull;

public class ShardCacheViewImpl extends ReadWriteLockCache<JDA> implements ShardCacheView {
    // Only used while holding the write-lock, everything else reads the snapshot
    protected final Int2ObjectMap<JDA> elements;
    private volatile Snapshot snapshot = Snapshot.EMPTY;

    public ShardCacheViewImpl() {
        this.elements = new Int2ObjectOpenHashMap<>();
    }

    public ShardCacheViewImpl(int initialCapacity) {
        this.elements = new Int2ObjectOpenHashMap<>(initialCapacity);
    }

    @Override
    protected void onReleaseWriteLock() {
        if (lock.getWriteHoldCount() == 1) {
            this.snapshot = Snapshot.of(elements);
        }
    }

    private Snapshot getSnapshot() {
        // The thread that is currently writing has to see its own changes
        return lock.isWriteLockedByCurrentThread() ? Snapshot.of(elements) : snapshot;
    }

    public void clear() {
        try (UnlockHook hook = writeLock()) {
            elements.clear();
        }
    }

    public JDA remove(int shardId) {
        try (UnlockHook hook = writeLock()) {
            return elements.remove(shardId);
        }
    }

    public Int2ObjectMap<JDA> getMap() {
        if (!lock.writeLock().isHeldByCurrentThread()) {
            throw new IllegalStateException("Cannot access map without holding write lock!");
        }
        return elements;
    }

    public IntSet keySet() {
        return new IntOpenHashSet(getSnapshot().map().keySet());
    }

    @Override
    public void forEach(Consumer<? super JDA> action) {
        getSnapshot().list().forEach(action);
    }

    @Nonnull
    @Override
    public List<JDA> asList() {
        return getSnapshot().list();
    }

    @Nonnull
    @Override
    public Set<JDA> asSet() {
        return getSnapshot().set();
    }

    @Nonnull
    @Override
    public LockIterator<JDA> lockedIterator() {
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            Iterator<JDA> directIterator = elements.values().iterator();
            return new LockIterator<>(directIterator, readLock);
        } catch (Throwable t) {
            readLock.unlock();
            throw t;
        }
    }

    @Override
    public long size() {
        return getSnapshot().list().size();
    }

    @Override
    public boolean isEmpty() {
        return getSnapshot().list().isEmpty();
    }

    @Nonnull
    @Override
    public List<JDA> getElementsByName(@Nonnull String name, boolean ignoreCase) {
        Checks.notEmpty(name, "Name");

        List<JDA> list = new ArrayList<>();
        for (JDA elem : asList()) {
            String elementName = elem.getShardInfo().getShardString();
            if (elementName != null && Helpers.equals(elementName, name, ignoreCase)) {
                list.add(elem);
            }
        }
        return list;
    }

    @Override
    public Spliterator<JDA> spliterator() {
        return asList().spliterator();
    }

    @Nonnull
    @Override
    public Stream<JDA> stream() {
        return StreamSupport.stream(spliterator(), false);
    }

    @Nonnull
    @Override
    public Stream<JDA> parallelStream() {
        return StreamSupport.stream(spliterator(), true);
    }

    @Nonnull
    @Override
    public Iterator<JDA> iterator() {
        return asList().iterator();
    }

    @Override
    public JDA getElementById(int id) {
        return getSnapshot().map().get(id);
    }

    @Override
    public int hashCode() {
        return getSnapshot().map().hashCode();
    }

    @Override
    public boolean equals(Object obj) {
        if (obj == this) {
            return true;
        }
        if (!(obj instanceof ShardCacheViewImpl view)) {
            return false;
        }
        return getSnapshot().map().equals(view.getSnapshot().map());
    }

    @Override
    public String toString() {
        return asList().toString();
    }

    private record Snapshot(Int2ObjectMap<JDA> map, List<JDA> list, Set<JDA> set) {
        private static final Snapshot EMPTY = new Snapshot(Int2ObjectMaps.emptyMap(), List.of(), Set.of());

        private static Snapshot of(Int2ObjectMap<JDA> elements) {
            if (elements.isEmpty()) {
                return EMPTY;
            }
            return new Snapshot(
                    new Int2ObjectOpenHashMap<>(elements),
                    List.copyOf(elements.values()),
                    Collections.unmodifiableSet(new HashSet<>(elements.values())));
        }
    }

    public static class UnifiedShardCacheViewImpl implements ShardCacheView {
        protected final Supplier<? extends Stream<? extends ShardCacheView>> generator;

        public UnifiedShardCacheViewImpl(Supplier<? extends Stream<? extends ShardCacheView>> generator) {
            this.generator = generator;
        }

        @Override
        public long size() {
            return distinctStream().mapToLong(CacheView::size).sum();
        }

        @Override
        public boolean isEmpty() {
            return generator.get().allMatch(CacheView::isEmpty);
        }

        @Nonnull
        @Override
        public List<JDA> asList() {
            List<JDA> list = new ArrayList<>();
            stream().forEach(list::add);
            return List.copyOf(list);
        }

        @Nonnull
        @Override
        public Set<JDA> asSet() {
            Set<JDA> set = new HashSet<>();
            generator.get().flatMap(CacheView::stream).forEach(set::add);
            return Set.copyOf(set);
        }

        @Nonnull
        @Override
        public ClosableIterator<JDA> lockedIterator() {
            Iterator<? extends ShardCacheView> gen = this.generator.get().iterator();
            return new ChainedClosableIterator<>(gen);
        }

        @Nonnull
        @Override
        public List<JDA> getElementsByName(@Nonnull String name, boolean ignoreCase) {
            return distinctStream()
                    .flatMap(view -> view.getElementsByName(name, ignoreCase).stream())
                    .toList();
        }

        @Override
        public JDA getElementById(int id) {
            return generator
                    .get()
                    .map(view -> view.getElementById(id))
                    .filter(Objects::nonNull)
                    .findFirst()
                    .orElse(null);
        }

        @Nonnull
        @Override
        public Stream<JDA> stream() {
            return generator.get().flatMap(CacheView::stream).distinct();
        }

        @Nonnull
        @Override
        public Stream<JDA> parallelStream() {
            return generator.get().flatMap(CacheView::parallelStream).distinct();
        }

        @Nonnull
        @Override
        public Iterator<JDA> iterator() {
            return stream().iterator();
        }

        protected Stream<? extends ShardCacheView> distinctStream() {
            return generator.get().distinct();
        }
    }
}
