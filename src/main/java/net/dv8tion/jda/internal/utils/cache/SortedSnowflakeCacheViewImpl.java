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

import net.dv8tion.jda.api.entities.ISnowflake;
import net.dv8tion.jda.api.utils.MiscUtil;
import net.dv8tion.jda.api.utils.cache.SortedSnowflakeCacheView;

import java.util.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

import javax.annotation.Nonnull;

public class SortedSnowflakeCacheViewImpl<T extends ISnowflake & Comparable<? super T>>
        extends SnowflakeCacheViewImpl<T> implements SortedSnowflakeCacheView<T> {
    protected static final int SPLIT_CHARACTERISTICS =
            Spliterator.IMMUTABLE | Spliterator.ORDERED | Spliterator.NONNULL;

    protected final Comparator<T> comparator;

    public SortedSnowflakeCacheViewImpl(Class<T> type, Comparator<T> comparator) {
        this(type, null, comparator);
    }

    public SortedSnowflakeCacheViewImpl(Class<T> type, Function<T, String> nameMapper, Comparator<T> comparator) {
        super(type, nameMapper);
        this.comparator = comparator;
    }

    public SortedSnowflakeCacheViewImpl(
            Class<T> type, Function<T, String> nameMapper, Comparator<T> comparator, int initialCapacity) {
        super(type, nameMapper, initialCapacity);
        this.comparator = comparator;
    }

    @Override
    public void forEach(@Nonnull Consumer<? super T> action) {
        Objects.requireNonNull(action);
        asList().forEach(action);
    }

    @Override
    public void forEachUnordered(@Nonnull Consumer<? super T> action) {
        super.forEach(action);
    }

    @Nonnull
    @Override
    public List<T> asList() {
        List<T> cached = getCachedList();
        if (cached != null) {
            return cached;
        }
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            List<T> list = getCachedList();
            if (list != null) {
                return list;
            }
            if (elements.isEmpty()) {
                return List.of();
            }
            list = new ArrayList<>(elements.size());
            list.addAll(elements.values());
            if (list.size() > 1) {
                list.sort(comparator);
            }
            return cache(list);
        } finally {
            readLock.unlock();
        }
    }

    @Nonnull
    @Override
    public NavigableSet<T> asSet() {
        NavigableSet<T> cached = (NavigableSet<T>) getCachedSet();
        if (cached != null) {
            return cached;
        }
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            NavigableSet<T> set = (NavigableSet<T>) getCachedSet();
            if (set != null) {
                return set;
            }
            if (elements.isEmpty()) {
                return Collections.emptyNavigableSet();
            }
            set = new TreeSet<>(comparator);
            set.addAll(elements.values());
            return cache(set);
        } finally {
            readLock.unlock();
        }
    }

    @Nonnull
    @Override
    public List<T> getElementsByName(@Nonnull String name, boolean ignoreCase) {
        List<T> filtered = super.getElementsByName(name, ignoreCase);
        if (filtered.size() > 1) {
            filtered.sort(comparator);
        }
        return filtered;
    }

    @Override
    public Spliterator<T> spliterator() {
        return asList().spliterator();
    }

    @Nonnull
    @Override
    public Stream<T> streamUnordered() {
        return super.stream();
    }

    @Nonnull
    @Override
    public Stream<T> parallelStreamUnordered() {
        return super.parallelStream();
    }

    @Nonnull
    @Override
    public Stream<T> stream() {
        return asList().stream();
    }

    @Nonnull
    @Override
    public Stream<T> parallelStream() {
        return asList().parallelStream();
    }

    @Nonnull
    @Override
    public Iterator<T> iterator() {
        return asList().iterator();
    }
}
