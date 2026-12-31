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
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.utils.ClosableIterator;
import net.dv8tion.jda.api.utils.LockIterator;
import net.dv8tion.jda.api.utils.MiscUtil;
import net.dv8tion.jda.api.utils.cache.ChannelCacheView;
import net.dv8tion.jda.internal.utils.Checks;
import net.dv8tion.jda.internal.utils.Helpers;
import net.dv8tion.jda.internal.utils.UnlockHook;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

public class ChannelCacheViewImpl<T extends Channel> extends ReadWriteLockCache<T> implements ChannelCacheView<T> {
    private static final ChannelType[] CHANNEL_TYPES = ChannelType.values();
    private static final ClassValue<ChannelType[]> CHANNEL_MATCHING_TYPES = createMatchingTypesCache(Channel.class);
    private static final ClassValue<ChannelType[]> GUILD_CHANNEL_MATCHING_TYPES =
            createMatchingTypesCache(GuildChannel.class);
    protected final Class<T> type;
    protected volatile ConcurrentHashMap<Class<?>, FilteredCacheView<?>> filteredViews;
    protected final EnumMap<ChannelType, OptimisticLong2ObjectMap<T>> caches = new EnumMap<>(ChannelType.class);

    public ChannelCacheViewImpl(Class<T> type) {
        this.type = type;
    }

    private static ClassValue<ChannelType[]> createMatchingTypesCache(Class<?> baseType) {
        return new ClassValue<>() {
            @Override
            protected ChannelType[] computeValue(Class<?> targetType) {
                EnumSet<ChannelType> matched = EnumSet.noneOf(ChannelType.class);
                boolean isValid = false;
                for (ChannelType channelType : CHANNEL_TYPES) {
                    isValid |= targetType.isAssignableFrom(channelType.getInterface());
                    ChannelType normalized = channelType.isThread() ? ChannelType.GUILD_PUBLIC_THREAD : channelType;
                    if (normalized != ChannelType.UNKNOWN
                            && baseType.isAssignableFrom(normalized.getInterface())
                            && targetType.isAssignableFrom(normalized.getInterface())) {
                        matched.add(normalized);
                    }
                }
                Checks.check(isValid, "Type %s is not a valid channel interface", targetType.getSimpleName());
                return matched.toArray(new ChannelType[0]);
            }
        };
    }

    // Store all threads under the same channel type,
    // makes it easier because the interface is shared
    protected ChannelType normalizeKey(ChannelType type) {
        return type.isThread() ? ChannelType.GUILD_PUBLIC_THREAD : type;
    }

    @Nullable
    @SuppressWarnings("unchecked")
    protected <C extends T> Long2ObjectMap<C> getMap(@Nonnull ChannelType type) {
        return (Long2ObjectMap<C>) caches.get(normalizeKey(type));
    }

    @Nonnull
    @SuppressWarnings("unchecked")
    protected <C extends T> Long2ObjectMap<C> getOrCreateMap(@Nonnull ChannelType channelType) {
        ChannelType key = normalizeKey(channelType);
        OptimisticLong2ObjectMap<T> map = caches.get(key);
        if (map == null) {
            if (key == ChannelType.UNKNOWN || !this.type.isAssignableFrom(key.getInterface())) {
                throw new IllegalArgumentException("ChannelType " + channelType + " is not supported by this cache!");
            }
            map = new OptimisticLong2ObjectMap<>(4);
            caches.put(key, map);
        }
        return (Long2ObjectMap<C>) map;
    }

    @Nullable
    @SuppressWarnings("unchecked")
    public <C extends T> C put(C element) {
        if (lock.getReadHoldCount() > 0) {
            throw new IllegalStateException("Unable to acquire write-lock while holding read-lock!");
        }
        ReentrantReadWriteLock.WriteLock writeLock = lock.writeLock();
        MiscUtil.tryLock(writeLock);
        beginWriteLocked();
        try {
            onAcquireWriteLock();
            clearCachedLists();
            return (C) getOrCreateMap(element.getType()).put(element.getIdLong(), element);
        } finally {
            endWriteLocked();
            writeLock.unlock();
        }
    }

    @Nullable
    @SuppressWarnings({"unchecked", "TypeParameterUnusedInFormals"})
    public <C extends T> C remove(ChannelType type, long id) {
        if (lock.getReadHoldCount() > 0) {
            throw new IllegalStateException("Unable to acquire write-lock while holding read-lock!");
        }
        ReentrantReadWriteLock.WriteLock writeLock = lock.writeLock();
        MiscUtil.tryLock(writeLock);
        beginWriteLocked();
        try {
            onAcquireWriteLock();
            Long2ObjectMap<T> map = getMap(type);
            T removed = map == null ? null : map.remove(id);
            if (removed != null) {
                clearCachedLists();
            }
            return (C) removed;
        } finally {
            endWriteLocked();
            writeLock.unlock();
        }
    }

    public <C extends T> C remove(C channel) {
        return remove(channel.getType(), channel.getIdLong());
    }

    public <C extends T> void removeIf(Class<C> typeFilter, Predicate<? super C> predicate) {
        try (UnlockHook hook = writeLock()) {
            ofType(typeFilter).removeIf(predicate);
        }
    }

    public void clear() {
        try (UnlockHook hook = writeLock()) {
            caches.values().forEach(Map::clear);
        }
    }

    protected ConcurrentHashMap<Class<?>, FilteredCacheView<?>> getOrCreateFilteredViews() {
        ConcurrentHashMap<Class<?>, FilteredCacheView<?>> views = this.filteredViews;
        if (views == null) {
            synchronized (this) {
                views = this.filteredViews;
                if (views == null) {
                    views = new ConcurrentHashMap<>(4);
                    this.filteredViews = views;
                }
            }
        }
        return views;
    }

    protected <C extends T> FilteredCacheView<C> createFilteredView(@Nonnull Class<C> type) {
        return new FilteredCacheView<>(type);
    }

    @Nonnull
    @Override
    @SuppressWarnings("unchecked")
    public <C extends T> FilteredCacheView<C> ofType(@Nonnull Class<C> type) {
        Checks.notNull(type, "Type");
        ConcurrentHashMap<Class<?>, FilteredCacheView<?>> views = getOrCreateFilteredViews();
        FilteredCacheView<?> existing = views.get(type);
        if (existing != null) {
            return (FilteredCacheView<C>) existing;
        }
        FilteredCacheView<C> created = createFilteredView(type);
        FilteredCacheView<?> race = views.putIfAbsent(type, created);
        return race != null ? (FilteredCacheView<C>) race : created;
    }

    @Override
    public void forEach(Consumer<? super T> action) {
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            for (Long2ObjectMap<T> cache : caches.values()) {
                cache.values().forEach(action);
            }
        } finally {
            readLock.unlock();
        }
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
            int total = 0;
            for (Long2ObjectMap<T> cache : caches.values()) {
                total += cache.size();
            }
            if (total == 0) {
                return List.of();
            }
            List<T> newList = new ArrayList<>(total);
            for (Long2ObjectMap<T> cache : caches.values()) {
                newList.addAll(cache.values());
            }
            return cache(newList);
        } finally {
            readLock.unlock();
        }
    }

    @Nonnull
    @Override
    public Set<T> asSet() {
        Set<T> set = getCachedSet();
        if (set != null) {
            return set;
        }
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            set = getCachedSet();
            if (set != null) {
                return set;
            }
            int total = 0;
            for (Long2ObjectMap<T> cache : caches.values()) {
                total += cache.size();
            }
            if (total == 0) {
                return Set.of();
            }
            Set<T> newSet = HashSet.newHashSet(total);
            for (Long2ObjectMap<T> cache : caches.values()) {
                newSet.addAll(cache.values());
            }
            return cache(newSet);
        } finally {
            readLock.unlock();
        }
    }

    @Nonnull
    @Override
    public ClosableIterator<T> lockedIterator() {
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            Iterator<T> directIterator = caches.values().stream()
                    .flatMap(map -> map.values().stream())
                    .iterator();
            return new LockIterator<>(directIterator, readLock);
        } catch (Throwable t) {
            readLock.unlock();
            throw t;
        }
    }

    /**
     * Looks up a channel without acquiring the lock.
     *
     * @return The channel, null if there is none, or {@link OptimisticLong2ObjectMap#RETRY} if the read-lock is needed
     */
    @SuppressWarnings("ReferenceEquality")
    private Object tryGetElement(ChannelType[] types, long id) {
        int stamp = getReadStamp();
        if (!isReadable(stamp)) {
            return OptimisticLong2ObjectMap.RETRY;
        }
        Object element = null;
        for (ChannelType channelType : types) {
            OptimisticLong2ObjectMap<T> map = caches.get(channelType);
            if (map != null) {
                element = map.tryGet(id);
                if (element != null) {
                    break;
                }
            }
        }
        return element != OptimisticLong2ObjectMap.RETRY && isUnchanged(stamp)
                ? element
                : OptimisticLong2ObjectMap.RETRY;
    }

    /**
     * Counts the channels without acquiring the lock.
     *
     * @return The amount of channels, or -1 if the read-lock is needed
     */
    private long tryGetSize(ChannelType[] types) {
        int stamp = getReadStamp();
        if (!isReadable(stamp)) {
            return -1;
        }
        long total = 0;
        for (ChannelType channelType : types) {
            Long2ObjectMap<T> map = caches.get(channelType);
            if (map != null) {
                total += map.size();
            }
        }
        return isUnchanged(stamp) ? total : -1;
    }

    @Override
    public long size() {
        long size = tryGetSize(CHANNEL_TYPES);
        if (size >= 0) {
            return size;
        }
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            long total = 0;
            for (Long2ObjectMap<T> cache : caches.values()) {
                total += cache.size();
            }
            return total;
        } finally {
            readLock.unlock();
        }
    }

    @Override
    public boolean isEmpty() {
        long size = tryGetSize(CHANNEL_TYPES);
        if (size >= 0) {
            return size == 0;
        }
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            for (Long2ObjectMap<T> cache : caches.values()) {
                if (!cache.isEmpty()) {
                    return false;
                }
            }
            return true;
        } finally {
            readLock.unlock();
        }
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
        return list == null ? List.of() : Collections.unmodifiableList(list);
    }

    @Nonnull
    @Override
    public Stream<T> stream() {
        return this.asList().stream();
    }

    @Nonnull
    @Override
    public Stream<T> parallelStream() {
        return this.asList().parallelStream();
    }

    @Nullable
    @Override
    @SuppressWarnings({"unchecked", "ReferenceEquality"})
    public T getElementById(long id) {
        Object result = tryGetElement(CHANNEL_TYPES, id);
        if (result != OptimisticLong2ObjectMap.RETRY) {
            return (T) result;
        }
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            for (Long2ObjectMap<? extends T> cache : caches.values()) {
                T element = cache.get(id);
                if (element != null) {
                    return element;
                }
            }
            return null;
        } finally {
            readLock.unlock();
        }
    }

    @Override
    @SuppressWarnings({"unchecked", "ReferenceEquality"})
    public T getElementById(@Nonnull ChannelType type, long id) {
        Checks.notNull(type, "ChannelType");
        int stamp = getReadStamp();
        if (isReadable(stamp)) {
            OptimisticLong2ObjectMap<T> map = caches.get(normalizeKey(type));
            Object element = map == null ? null : map.tryGet(id);
            if (element != OptimisticLong2ObjectMap.RETRY && isUnchanged(stamp)) {
                return (T) element;
            }
        }
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            Long2ObjectMap<T> map = getMap(type);
            return map == null ? null : map.get(id);
        } finally {
            readLock.unlock();
        }
    }

    @Nonnull
    @Override
    public Iterator<T> iterator() {
        return stream().iterator();
    }

    public class FilteredCacheView<C extends T> implements ChannelCacheView<C> {
        protected final Class<C> type;
        protected final ChannelType[] matchingTypes;

        protected FilteredCacheView(Class<C> type) {
            Checks.notNull(type, "Type");
            this.type = type;
            Class<?> ownerClass = ChannelCacheViewImpl.this.getClass();
            if (ownerClass == ChannelCacheViewImpl.class || ownerClass == SortedChannelCacheViewImpl.class) {
                ClassValue<ChannelType[]> cache = ChannelCacheViewImpl.this.type == GuildChannel.class
                        ? GUILD_CHANNEL_MATCHING_TYPES
                        : ChannelCacheViewImpl.this.type == Channel.class ? CHANNEL_MATCHING_TYPES : null;
                if (cache != null) {
                    this.matchingTypes = cache.get(type);
                    return;
                }
            }
            checkChannelInterface(type);
            EnumSet<ChannelType> matched = EnumSet.noneOf(ChannelType.class);
            for (ChannelType channelType : CHANNEL_TYPES) {
                ChannelType normalized = normalizeKey(channelType);
                if (normalized != ChannelType.UNKNOWN
                        && ChannelCacheViewImpl.this.type.isAssignableFrom(normalized.getInterface())
                        && type.isAssignableFrom(normalized.getInterface())) {
                    matched.add(normalized);
                }
            }
            this.matchingTypes = matched.toArray(new ChannelType[0]);
        }

        private void checkChannelInterface(Class<C> type) {
            boolean isValidInterfaceType = false;
            for (ChannelType channelType : CHANNEL_TYPES) {
                isValidInterfaceType |= type.isAssignableFrom(channelType.getInterface());
            }
            Checks.check(isValidInterfaceType, "Type %s is not a valid channel interface", type.getSimpleName());
        }

        @Override
        public void forEach(Consumer<? super C> action) {
            Objects.requireNonNull(action);
            ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
            MiscUtil.tryLock(readLock);
            try {
                onAcquireReadLock();
                for (ChannelType ct : matchingTypes) {
                    Long2ObjectMap<C> map = getMap(ct);
                    if (map != null && !map.isEmpty()) {
                        for (C channel : map.values()) {
                            action.accept(channel);
                        }
                    }
                }
            } finally {
                readLock.unlock();
            }
        }

        protected void removeIf(Predicate<? super C> filter) {
            for (ChannelType ct : matchingTypes) {
                Long2ObjectMap<C> map = getMap(ct);
                if (map != null) {
                    map.values().removeIf(filter);
                }
            }
        }

        @Nonnull
        @Override
        public List<C> asList() {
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
                List<C> list = new ArrayList<>(total);
                for (ChannelType ct : matchingTypes) {
                    Long2ObjectMap<C> map = getMap(ct);
                    if (map != null && !map.isEmpty()) {
                        list.addAll(map.values());
                    }
                }
                return Collections.unmodifiableList(list);
            } finally {
                readLock.unlock();
            }
        }

        @Nonnull
        @Override
        public Set<C> asSet() {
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
                    return Set.of();
                }
                Set<C> set = HashSet.newHashSet(total);
                for (ChannelType ct : matchingTypes) {
                    Long2ObjectMap<C> map = getMap(ct);
                    if (map != null && !map.isEmpty()) {
                        set.addAll(map.values());
                    }
                }
                return Collections.unmodifiableSet(set);
            } finally {
                readLock.unlock();
            }
        }

        @Nonnull
        @Override
        @SuppressWarnings("unchecked")
        public ClosableIterator<C> lockedIterator() {
            ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
            MiscUtil.tryLock(readLock);
            try {
                Iterator<C> directIterator = Arrays.stream(matchingTypes)
                        .map(ct -> (Long2ObjectMap<C>) caches.get(ct))
                        .filter(Objects::nonNull)
                        .flatMap(map -> map.values().stream())
                        .iterator();
                return new LockIterator<>(directIterator, readLock);
            } catch (Throwable t) {
                readLock.unlock();
                throw t;
            }
        }

        @Override
        public long size() {
            long size = tryGetSize(matchingTypes);
            if (size >= 0) {
                return size;
            }
            ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
            MiscUtil.tryLock(readLock);
            try {
                long total = 0;
                for (ChannelType ct : matchingTypes) {
                    Long2ObjectMap<C> map = getMap(ct);
                    if (map != null) {
                        total += map.size();
                    }
                }
                return total;
            } finally {
                readLock.unlock();
            }
        }

        @Override
        public boolean isEmpty() {
            long size = tryGetSize(matchingTypes);
            if (size >= 0) {
                return size == 0;
            }
            ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
            MiscUtil.tryLock(readLock);
            try {
                for (ChannelType ct : matchingTypes) {
                    Long2ObjectMap<C> map = getMap(ct);
                    if (map != null && !map.isEmpty()) {
                        return false;
                    }
                }
                return true;
            } finally {
                readLock.unlock();
            }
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
            return list == null ? List.of() : Collections.unmodifiableList(list);
        }

        @Nonnull
        @Override
        public Stream<C> stream() {
            return asList().stream();
        }

        @Nonnull
        @Override
        public Stream<C> parallelStream() {
            return asList().parallelStream();
        }

        @Nonnull
        @Override
        public <C1 extends C> ChannelCacheView<C1> ofType(@Nonnull Class<C1> type) {
            return ChannelCacheViewImpl.this.ofType(type);
        }

        @Nullable
        @Override
        public C getElementById(@Nonnull ChannelType type, long id) {
            T channel = ChannelCacheViewImpl.this.getElementById(type, id);
            return this.type.isInstance(channel) ? this.type.cast(channel) : null;
        }

        @Nullable
        @Override
        @SuppressWarnings({"unchecked", "ReferenceEquality"})
        public C getElementById(long id) {
            Object result = tryGetElement(matchingTypes, id);
            if (result != OptimisticLong2ObjectMap.RETRY) {
                return (C) result;
            }
            ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
            MiscUtil.tryLock(readLock);
            try {
                for (ChannelType ct : matchingTypes) {
                    Long2ObjectMap<C> map = getMap(ct);
                    if (map != null) {
                        C element = map.get(id);
                        if (element != null) {
                            return element;
                        }
                    }
                }
                return null;
            } finally {
                readLock.unlock();
            }
        }

        @Nonnull
        @Override
        public Iterator<C> iterator() {
            return asList().iterator();
        }
    }
}
