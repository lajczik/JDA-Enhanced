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

package net.dv8tion.jda.internal.utils;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.Objects;
import java.util.RandomAccess;

import javax.annotation.Nonnull;

/**
 * Thread-safe list which only supports adding elements at the end.
 *
 * <p>Reads never need a lock. The iterators use a snapshot, similar to {@link java.util.concurrent.CopyOnWriteArrayList},
 * but adding elements does not copy the entire list each time.
 */
public final class AppendOnlyList<T> extends AbstractList<T> implements RandomAccess {
    private static final Object[] EMPTY = {};

    // Elements below the published size are never modified
    private volatile Object[] elements = EMPTY;
    private volatile int size;

    @Override
    @SuppressWarnings("unchecked")
    public T get(int index) {
        // The size has to be read first, the array is always published before the size
        Objects.checkIndex(index, size);
        return (T) elements[index];
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public synchronized boolean add(T element) {
        int oldSize = size;
        ensureCapacity(oldSize + 1)[oldSize] = element;
        size = oldSize + 1;
        return true;
    }

    @Override
    public synchronized boolean addAll(@Nonnull Collection<? extends T> collection) {
        Object[] added = collection.toArray();
        if (added.length == 0) {
            return false;
        }
        int oldSize = size;
        System.arraycopy(added, 0, ensureCapacity(oldSize + added.length), oldSize, added.length);
        size = oldSize + added.length;
        return true;
    }

    private Object[] ensureCapacity(int capacity) {
        Object[] current = elements;
        if (current.length < capacity) {
            current = Arrays.copyOf(current, Math.max(capacity, current.length + (current.length >> 1)));
            elements = current;
        }
        return current;
    }

    @Nonnull
    @Override
    public Iterator<T> iterator() {
        // The sublist has a fixed size, so it is not affected by elements that are added later
        return subList(0, size).iterator();
    }

    @Nonnull
    @Override
    public Object[] toArray() {
        int currentSize = size;
        return Arrays.copyOf(elements, currentSize, Object[].class);
    }
}
