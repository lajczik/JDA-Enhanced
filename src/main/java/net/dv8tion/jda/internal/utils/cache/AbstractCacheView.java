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

import it.unimi.dsi.fastutil.longs.*;
import net.dv8tion.jda.api.utils.LockIterator;
import net.dv8tion.jda.api.utils.MiscUtil;
import net.dv8tion.jda.api.utils.cache.CacheView;
import net.dv8tion.jda.internal.utils.Checks;
import net.dv8tion.jda.internal.utils.UnlockHook;

import java.util.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import javax.annotation.Nonnull;

public abstract class AbstractCacheView<T> extends ReadWriteLockCache<T> implements CacheView<T> {
    private static final int TRIM_THRESHOLD = 256;
    private static final int MIN_TRIM_CAPACITY = 16;

    protected Long2ObjectMap<T> elements;
    protected final Function<T, String> nameMapper;
    protected volatile int cachedSize;
    private int highWaterSize;

    protected AbstractCacheView(Class<T> type, Function<T, String> nameMapper) {
        this(type, nameMapper, Long2ObjectOpenHashMap.DEFAULT_INITIAL_SIZE);
    }

    protected AbstractCacheView(Class<T> type, Function<T, String> nameMapper, int initialCapacity) {
        this.nameMapper = nameMapper;
        this.elements =
                initialCapacity == 0 ? Long2ObjectMaps.emptyMap() : new OptimisticLong2ObjectMap<>(initialCapacity);
    }

    public void clear() {
        ReentrantReadWriteLock.WriteLock writeLock = lock.writeLock();
        if (lock.getReadHoldCount() > 0) {
            throw new IllegalStateException("Unable to acquire write-lock while holding read-lock!");
        }
        MiscUtil.tryLock(writeLock);
        beginWriteLocked();
        try {
            onAcquireWriteLock();
            clearCachedLists();
            if (!elements.isEmpty()) {
                elements.clear();
                if (elements instanceof Long2ObjectOpenHashMap<T> map && highWaterSize >= TRIM_THRESHOLD) {
                    map.trim(MIN_TRIM_CAPACITY);
                }
            }
            this.highWaterSize = 0;
            this.cachedSize = 0;
        } finally {
            endWriteLocked();
            writeLock.unlock();
        }
    }

    @Override
    protected void onReleaseWriteLock() {
        updateSizeAndTrimLocked();
    }

    private void updateSizeAndTrimLocked() {
        int size = elements.size();
        if (size > highWaterSize) {
            highWaterSize = size;
        } else if (elements instanceof Long2ObjectOpenHashMap<T> map
                && highWaterSize >= TRIM_THRESHOLD
                && size <= (highWaterSize >>> 2)) {
            int target = Math.max(MIN_TRIM_CAPACITY, size);
            map.trim(target);
            highWaterSize = target;
        }
        this.cachedSize = size;
    }

    public int sizeFast() {
        return lock.isWriteLockedByCurrentThread() ? elements.size() : cachedSize;
    }

    public boolean isEmptyFast() {
        return sizeFast() == 0;
    }

    public Long2ObjectMap<T> getMap() {
        if (!lock.writeLock().isHeldByCurrentThread()) {
            throw new IllegalStateException("Cannot access map directly without holding write lock!");
        }
        if (!(elements instanceof Long2ObjectOpenHashMap)) {
            elements = new OptimisticLong2ObjectMap<>(2);
        }
        return elements;
    }

    /**
     * Looks up an element by id.
     *
     * <p>This first tries to read the element without acquiring the lock.
     * The result is only used if no write happened in the meantime, otherwise this waits for the read-lock.
     *
     * @param  id
     *         The id of the element
     *
     * @return The cached element or null
     */
    @SuppressWarnings({"unchecked", "ReferenceEquality"})
    public T get(long id) {
        int stamp = getReadStamp();
        if (isReadable(stamp) && elements instanceof OptimisticLong2ObjectMap<T> map) {
            Object element = map.tryGet(id);
            if (element != OptimisticLong2ObjectMap.RETRY && isUnchanged(stamp)) {
                return (T) element;
            }
        }
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            return elements.get(id);
        } finally {
            readLock.unlock();
        }
    }

    public T remove(long id) {
        if (lock.getReadHoldCount() > 0) {
            throw new IllegalStateException("Unable to acquire write-lock while holding read-lock!");
        }
        ReentrantReadWriteLock.WriteLock writeLock = lock.writeLock();
        MiscUtil.tryLock(writeLock);
        beginWriteLocked();
        try {
            onAcquireWriteLock();
            T removed = elements.isEmpty() ? null : elements.remove(id);
            if (removed != null) {
                clearCachedLists();
                updateSizeAndTrimLocked();
            }
            return removed;
        } finally {
            endWriteLocked();
            writeLock.unlock();
        }
    }

    public LongSet keySet() {
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            return new LongOpenHashSet(elements.keySet());
        } finally {
            readLock.unlock();
        }
    }

    /**
     * Removes all ids from the provided set, which are cached in this view.
     *
     * @param ids
     *        The ids to filter
     */
    public void removeCachedIds(@Nonnull LongSet ids) {
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            // Always walk through the smaller side
            if (ids.size() <= elements.size()) {
                ids.removeIf((long id) -> elements.containsKey(id));
            } else {
                elements.keySet().forEach((long id) -> ids.remove(id));
            }
        } finally {
            readLock.unlock();
        }
    }

    @Override
    public void forEach(Consumer<? super T> action) {
        Objects.requireNonNull(action);
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            for (T elem : elements.values()) {
                action.accept(elem);
            }
        } finally {
            readLock.unlock();
        }
    }

    @Nonnull
    @Override
    public LockIterator<T> lockedIterator() {
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            Iterator<T> directIterator = elements.values().iterator();
            return new LockIterator<>(directIterator, readLock);
        } catch (Throwable t) {
            readLock.unlock();
            throw t;
        }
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
            return cache(list);
        } finally {
            readLock.unlock();
        }
    }

    @Nonnull
    @Override
    public Set<T> asSet() {
        Set<T> cached = getCachedSet();
        if (cached != null) {
            return cached;
        }
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            Set<T> set = getCachedSet();
            if (set != null) {
                return set;
            }
            if (elements.isEmpty()) {
                return Set.of();
            }
            set = HashSet.newHashSet(elements.size());
            set.addAll(elements.values());
            return cache(set);
        } finally {
            readLock.unlock();
        }
    }

    @Override
    public long size() {
        return sizeFast();
    }

    @Override
    public boolean isEmpty() {
        return isEmptyFast();
    }

    @Nonnull
    @Override
    public List<T> getElementsByName(@Nonnull String name, boolean ignoreCase) {
        Checks.notEmpty(name, "Name");
        if (nameMapper == null) { // no getName method available
            throw new UnsupportedOperationException("The contained elements are not assigned with names.");
        }
        List<T> list = null;
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            if (elements.isEmpty()) {
                return List.of();
            }
            for (T elem : elements.values()) {
                String elementName = nameMapper.apply(elem);
                if (elementName != null && equals(ignoreCase, elementName, name)) {
                    if (list == null) {
                        list = new ArrayList<>();
                    }
                    list.add(elem);
                }
            }
        } finally {
            readLock.unlock();
        }
        return list == null ? List.of() : list;
    }

    @Override
    public Spliterator<T> spliterator() {
        return asList().spliterator();
    }

    @Nonnull
    @Override
    public Stream<T> stream() {
        return StreamSupport.stream(spliterator(), false);
    }

    @Nonnull
    @Override
    public Stream<T> parallelStream() {
        return StreamSupport.stream(spliterator(), true);
    }

    @Nonnull
    @Override
    @SuppressWarnings("unchecked")
    public Iterator<T> iterator() {
        List<T> cached = getCachedList();
        if (cached != null) {
            return cached.iterator();
        }
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            if (elements.isEmpty()) {
                return Collections.emptyIterator();
            }
            return (Iterator<T>) Arrays.asList(elements.values().toArray()).iterator();
        } finally {
            readLock.unlock();
        }
    }

    @Override
    public String toString() {
        return asList().toString();
    }

    @Override
    public int hashCode() {
        try (UnlockHook hook = readLock()) {
            return elements.hashCode();
        }
    }

    @Override
    public boolean equals(Object obj) {
        if (obj == this) {
            return true;
        }
        if (!(obj instanceof AbstractCacheView)) {
            return false;
        }
        AbstractCacheView<?> view = (AbstractCacheView<?>) obj;
        try (UnlockHook hook = readLock();
                UnlockHook otherHook = view.readLock()) {
            return this.elements.equals(view.elements);
        }
    }

    protected boolean equals(boolean ignoreCase, String first, String second) {
        return ignoreCase ? first.equalsIgnoreCase(second) : first.equals(second);
    }
}
