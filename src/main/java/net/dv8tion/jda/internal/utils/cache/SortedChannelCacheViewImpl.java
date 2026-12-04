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

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.dv8tion.jda.api.entities.channel.Channel;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.utils.MiscUtil;
import net.dv8tion.jda.api.utils.cache.SortedChannelCacheView;
import net.dv8tion.jda.internal.utils.Checks;
import net.dv8tion.jda.internal.utils.Helpers;

import java.util.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.stream.Stream;

import javax.annotation.Nonnull;

public class SortedChannelCacheViewImpl<T extends Channel & Comparable<? super T>> extends ChannelCacheViewImpl<T>
        implements SortedChannelCacheView<T> {
    public SortedChannelCacheViewImpl(Class<T> type) {
        super(type);
    }

    @Override
    protected <C extends T> FilteredCacheView<C> createFilteredView(@Nonnull Class<C> type) {
        return new SortedFilteredCacheView<>(type);
    }

    @Nonnull
    @Override
    public <C extends T> SortedFilteredCacheView<C> ofType(@Nonnull Class<C> type) {
        return (SortedFilteredCacheView<C>) super.ofType(type);
    }

    @Nonnull
    @Override
    public List<T> asList() {
        List<T> list = getCachedList();
        if (list != null) {
            return list;
        }
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            list = getCachedList();
            if (list != null) {
                return list;
            }
            NavigableSet<T> cachedSet = (NavigableSet<T>) getCachedSet();
            if (cachedSet != null) {
                if (cachedSet.isEmpty()) {
                    return List.of();
                }
                return cache(new ArrayList<>(cachedSet));
            }
            int total = 0;
            for (Long2ObjectMap<T> cache : caches.values()) {
                total += cache.size();
            }
            if (total == 0) {
                return List.of();
            }
            List<T> newList = new ArrayList<>(total);
            for (Long2ObjectMap<T> cache : caches.values()) {
                if (!cache.isEmpty()) {
                    newList.addAll(cache.values());
                }
            }
            if (newList.size() > 1) {
                newList.sort(Comparator.naturalOrder());
            }
            return cache(newList);
        } finally {
            readLock.unlock();
        }
    }

    @Nonnull
    @Override
    public NavigableSet<T> asSet() {
        NavigableSet<T> set = (NavigableSet<T>) getCachedSet();
        if (set != null) {
            return set;
        }
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            set = (NavigableSet<T>) getCachedSet();
            if (set != null) {
                return set;
            }
            int total = 0;
            for (Long2ObjectMap<T> cache : caches.values()) {
                total += cache.size();
            }
            if (total == 0) {
                return Collections.emptyNavigableSet();
            }
            NavigableSet<T> newSet = new TreeSet<>();
            for (Long2ObjectMap<T> cache : caches.values()) {
                if (!cache.isEmpty()) {
                    newSet.addAll(cache.values());
                }
            }
            return cache(newSet);
        } finally {
            readLock.unlock();
        }
    }

    @Override
    public void forEachUnordered(@Nonnull Consumer<? super T> action) {
        super.forEach(action);
    }

    @Override
    public void forEach(@Nonnull Consumer<? super T> action) {
        asList().forEach(action);
    }

    @Nonnull
    @Override
    public List<T> getElementsByName(@Nonnull String name, boolean ignoreCase) {
        Checks.notEmpty(name, "Name");
        List<T> list = null;
        T single = null;
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            for (Long2ObjectMap<T> cache : caches.values()) {
                if (cache.isEmpty()) {
                    continue;
                }
                for (T channel : cache.values()) {
                    if (Helpers.equals(channel.getName(), name, ignoreCase)) {
                        if (single == null && list == null) {
                            single = channel;
                        } else {
                            if (list == null) {
                                list = new ArrayList<>(4);
                                list.add(single);
                                single = null;
                            }
                            list.add(channel);
                        }
                    }
                }
            }
        } finally {
            readLock.unlock();
        }
        if (single != null) {
            return List.of(single);
        }
        if (list == null) {
            return List.of();
        }
        list.sort(Comparator.naturalOrder());
        return Collections.unmodifiableList(list);
    }

    @Nonnull
    @Override
    public Stream<T> streamUnordered() {
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            int total = 0;
            for (Long2ObjectMap<T> cache : caches.values()) {
                total += cache.size();
            }
            if (total == 0) {
                return Stream.empty();
            }
            List<T> elements = new ArrayList<>(total);
            for (Long2ObjectMap<T> cache : caches.values()) {
                if (!cache.isEmpty()) {
                    elements.addAll(cache.values());
                }
            }
            return elements.stream();
        } finally {
            readLock.unlock();
        }
    }

    @Nonnull
    @Override
    public Stream<T> parallelStreamUnordered() {
        return streamUnordered().parallel();
    }

    @Override
    public Spliterator<T> spliterator() {
        return asList().spliterator();
    }

    @Nonnull
    @Override
    public Iterator<T> iterator() {
        return asList().iterator();
    }

    public class SortedFilteredCacheView<C extends T> extends FilteredCacheView<C>
            implements SortedChannelCacheView<C> {
        protected SortedFilteredCacheView(Class<C> type) {
            super(type);
        }

        @Nonnull
        @Override
        public List<C> asList() {
            List<C> list;
            ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
            MiscUtil.tryLock(readLock);
            try {
                onAcquireReadLock();
                int total = 0;
                for (ChannelType ct : matchingTypes) {
                    Long2ObjectMap<C> map = getMap(ct);
                    if (map != null) {
                        total += map.size();
                    }
                }
                if (total == 0) {
                    return List.of();
                }
                list = new ArrayList<>(total);
                for (ChannelType ct : matchingTypes) {
                    Long2ObjectMap<C> map = getMap(ct);
                    if (map != null && !map.isEmpty()) {
                        list.addAll(map.values());
                    }
                }
            } finally {
                readLock.unlock();
            }
            if (list.size() > 1) {
                list.sort(Comparator.naturalOrder());
            }
            return Collections.unmodifiableList(list);
        }

        @Nonnull
        @Override
        public NavigableSet<C> asSet() {
            List<C> snapshot;
            ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
            MiscUtil.tryLock(readLock);
            try {
                onAcquireReadLock();
                int total = 0;
                for (ChannelType ct : matchingTypes) {
                    Long2ObjectMap<C> map = getMap(ct);
                    if (map != null) {
                        total += map.size();
                    }
                }
                if (total == 0) {
                    return Collections.emptyNavigableSet();
                }
                snapshot = new ArrayList<>(total);
                for (ChannelType ct : matchingTypes) {
                    Long2ObjectMap<C> map = getMap(ct);
                    if (map != null && !map.isEmpty()) {
                        snapshot.addAll(map.values());
                    }
                }
            } finally {
                readLock.unlock();
            }
            NavigableSet<C> set = new TreeSet<>(snapshot);
            return Collections.unmodifiableNavigableSet(set);
        }

        @Nonnull
        @Override
        public List<C> getElementsByName(@Nonnull String name, boolean ignoreCase) {
            Checks.notEmpty(name, "Name");
            List<C> list = null;
            C single = null;
            ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
            MiscUtil.tryLock(readLock);
            try {
                onAcquireReadLock();
                for (ChannelType ct : matchingTypes) {
                    Long2ObjectMap<C> map = getMap(ct);
                    if (map == null || map.isEmpty()) {
                        continue;
                    }
                    for (C channel : map.values()) {
                        if (Helpers.equals(name, channel.getName(), ignoreCase)) {
                            if (single == null && list == null) {
                                single = channel;
                            } else {
                                if (list == null) {
                                    list = new ArrayList<>(4);
                                    list.add(single);
                                    single = null;
                                }
                                list.add(channel);
                            }
                        }
                    }
                }
            } finally {
                readLock.unlock();
            }
            if (single != null) {
                return List.of(single);
            }
            if (list == null) {
                return List.of();
            }
            list.sort(Comparator.naturalOrder());
            return Collections.unmodifiableList(list);
        }

        @Nonnull
        @Override
        public Stream<C> streamUnordered() {
            ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
            MiscUtil.tryLock(readLock);
            try {
                onAcquireReadLock();
                int total = 0;
                for (ChannelType ct : matchingTypes) {
                    Long2ObjectMap<C> map = getMap(ct);
                    if (map != null) {
                        total += map.size();
                    }
                }
                if (total == 0) {
                    return Stream.empty();
                }
                List<C> elements = new ArrayList<>(total);
                for (ChannelType ct : matchingTypes) {
                    Long2ObjectMap<C> map = getMap(ct);
                    if (map != null && !map.isEmpty()) {
                        elements.addAll(map.values());
                    }
                }
                return elements.stream();
            } finally {
                readLock.unlock();
            }
        }

        @Nonnull
        @Override
        public Stream<C> parallelStreamUnordered() {
            return streamUnordered().parallel();
        }

        @Nonnull
        @Override
        public <C1 extends C> SortedChannelCacheView<C1> ofType(@Nonnull Class<C1> type) {
            return SortedChannelCacheViewImpl.this.ofType(type);
        }

        @Override
        public void forEachUnordered(@Nonnull Consumer<? super C> action) {
            super.forEach(action);
        }

        @Override
        public void forEach(Consumer<? super C> action) {
            asList().forEach(action);
        }
    }
}
