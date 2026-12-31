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

import net.dv8tion.jda.api.utils.MiscUtil;
import net.dv8tion.jda.internal.utils.UnlockHook;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.List;
import java.util.NavigableSet;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;

public abstract class ReadWriteLockCache<T> {
    private static final VarHandle VERSION;

    static {
        try {
            VERSION = MethodHandles.lookup().findVarHandle(ReadWriteLockCache.class, "version", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    protected final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    protected volatile WeakReference<List<T>> cachedList;
    protected volatile WeakReference<Set<T>> cachedSet;
    // Odd while a thread is modifying the elements, changes with every modification. See #getReadStamp()
    @SuppressWarnings("unused") // accessed through VERSION
    private int version;

    public UnlockHook writeLock() {
        if (lock.getReadHoldCount() > 0) {
            throw new IllegalStateException("Unable to acquire write-lock while holding read-lock!");
        }
        ReentrantReadWriteLock.WriteLock writeLock = lock.writeLock();
        MiscUtil.tryLock(writeLock);
        beginWriteLocked();
        onAcquireWriteLock();
        clearCachedLists();
        return new UnlockHook(writeLock) {
            @Override
            public void close() {
                try {
                    onReleaseWriteLock();
                } finally {
                    endWriteLocked();
                    super.close();
                }
            }
        };
    }

    /**
     * Has to be called right after acquiring the write-lock, before any of the elements are modified.
     */
    protected final void beginWriteLocked() {
        if (lock.getWriteHoldCount() == 1) {
            VERSION.setOpaque(this, (int) VERSION.get(this) + 1);
            // The odd version has to be visible before any of the modifications
            VarHandle.storeStoreFence();
        }
    }

    /**
     * Has to be called right before releasing the write-lock.
     */
    protected final void endWriteLocked() {
        if (lock.getWriteHoldCount() == 1) {
            VERSION.setRelease(this, (int) VERSION.get(this) + 1);
        }
    }

    /**
     * Starts reading the elements without acquiring the lock.
     *
     * <p>The elements must not be read if {@link #isReadable(int)} is false for this stamp.
     * The result can only be used if {@link #isUnchanged(int)} is true after reading all elements,
     * otherwise the read-lock has to be used.
     */
    protected final int getReadStamp() {
        return (int) VERSION.getAcquire(this);
    }

    protected static boolean isReadable(int stamp) {
        return (stamp & 1) == 0;
    }

    protected final boolean isUnchanged(int stamp) {
        // The version has to be checked after all reads of the elements
        VarHandle.loadLoadFence();
        return (int) VERSION.getOpaque(this) == stamp;
    }

    public UnlockHook readLock() {
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        onAcquireReadLock();
        return new UnlockHook(readLock);
    }

    public void clearCachedLists() {
        cachedList = null;
        cachedSet = null;
    }

    /**
     * Clears the cached lists after waiting for all readers.
     *
     * <p>Has to be used after changing the sort order of an element. With {@link #clearCachedLists()},
     * a concurrent reader could still cache a list that is sorted by the old order.
     */
    public void refreshCachedLists() {
        try (UnlockHook hook = writeLock()) {
            // Acquiring the write-lock already clears the lists
        }
    }

    protected void onAcquireWriteLock() {}

    protected void onAcquireReadLock() {}

    /**
     * Called when closing the hook of {@link #writeLock()}, while the lock is still held.
     */
    protected void onReleaseWriteLock() {}

    protected List<T> getCachedList() {
        // Read the field only once, a concurrent writer can clear it at any time
        WeakReference<List<T>> reference = cachedList;
        return reference == null ? null : reference.get();
    }

    protected Set<T> getCachedSet() {
        WeakReference<Set<T>> reference = cachedSet;
        return reference == null ? null : reference.get();
    }

    protected List<T> cache(List<T> list) {
        list = Collections.unmodifiableList(list);
        cachedList = new WeakReference<>(list);
        return list;
    }

    protected Set<T> cache(Set<T> set) {
        set = Collections.unmodifiableSet(set);
        cachedSet = new WeakReference<>(set);
        return set;
    }

    protected NavigableSet<T> cache(NavigableSet<T> set) {
        set = Collections.unmodifiableNavigableSet(set);
        cachedSet = new WeakReference<>(set);
        return set;
    }
}
