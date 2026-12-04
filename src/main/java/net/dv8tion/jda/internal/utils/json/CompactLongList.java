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

package net.dv8tion.jda.internal.utils.json;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Memory-compact {@link List} storing homogeneous {@code long} values (such as Discord
 * snowflake or 64-bit integer arrays) in a primitive {@code long[]} array without boxing
 * {@link Long} instances, promoting transparently on mixed-type mutations.
 */
public final class CompactLongList extends AbstractCompactList {
    private long[] values;

    public CompactLongList(long[] values, int size) {
        super(size);
        this.values = values;
    }

    public boolean hasPrimitiveLongs() {
        return hasPrimitives();
    }

    public long getPrimitive(int index) {
        Objects.checkIndex(index, size);
        return values[index];
    }

    @Override
    public int getIntPrimitive(int index) {
        return (int) getPrimitive(index);
    }

    @Override
    public long getLongPrimitive(int index) {
        return getPrimitive(index);
    }

    @Override
    public double getDoublePrimitive(int index) {
        return getPrimitive(index);
    }

    @Override
    public AbstractCompactList copyCompact() {
        return new CompactLongList(Arrays.copyOf(values, size), size);
    }

    public long[] copyPrimitives() {
        return Arrays.copyOf(values, size);
    }

    public LongList toLongList() {
        return LongArrayList.wrap(Arrays.copyOf(values, size));
    }

    @Override
    protected void copyPrimitivesTo(List<Object> target, int count) {
        for (int i = 0; i < count; i++) {
            target.add(values[i]);
        }
    }

    @Override
    protected void clearPrimitiveBacking() {
        values = null;
    }

    @Override
    public Object get(int index) {
        if (boxedFallback != null) {
            return boxedFallback.get(index);
        }
        Objects.checkIndex(index, size);
        return values[index];
    }

    @Override
    public Object set(int index, Object element) {
        if (boxedFallback != null) {
            return boxedFallback.set(index, element);
        }
        Objects.checkIndex(index, size);
        if (element instanceof Long l) {
            long prev = values[index];
            values[index] = l;
            return prev;
        }
        return promoteToBoxed().set(index, element);
    }

    @Override
    public void add(int index, Object element) {
        if (boxedFallback != null) {
            boxedFallback.add(index, element);
            modCount++;
            return;
        }
        Objects.checkIndex(index, size + 1);
        if (element instanceof Long l) {
            if (size == values.length) {
                values = Arrays.copyOf(values, nextCapacity(values.length));
            }
            int tail = size - index;
            if (tail > 0) {
                System.arraycopy(values, index, values, index + 1, tail);
            }
            values[index] = l;
            size++;
            modCount++;
            return;
        }
        promoteToBoxed().add(index, element);
        modCount++;
    }

    @Override
    public Object remove(int index) {
        if (boxedFallback != null) {
            Object removed = boxedFallback.remove(index);
            modCount++;
            return removed;
        }
        Objects.checkIndex(index, size);
        long prev = values[index];
        int tail = size - index - 1;
        if (tail > 0) {
            System.arraycopy(values, index + 1, values, index, tail);
        }
        size--;
        modCount++;
        return prev;
    }
}
