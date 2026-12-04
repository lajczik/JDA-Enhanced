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

import it.unimi.dsi.fastutil.bytes.ByteArrayList;
import it.unimi.dsi.fastutil.bytes.ByteList;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Memory-compact {@link List} storing homogeneous {@code byte} values (such as ETF byte-string
 * lists) in a primitive {@code byte[]} array without boxing {@link Byte} instances, promoting
 * transparently on mixed-type mutations.
 */
public final class CompactByteList extends AbstractCompactList {
    private byte[] values;

    public CompactByteList(byte[] values, int size) {
        super(size);
        this.values = values;
    }

    public byte getPrimitive(int index) {
        Objects.checkIndex(index, size);
        return values[index];
    }

    @Override
    public int getIntPrimitive(int index) {
        return getPrimitive(index);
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
        return new CompactByteList(Arrays.copyOf(values, size), size);
    }

    public byte[] copyPrimitives() {
        return Arrays.copyOf(values, size);
    }

    public ByteList toByteList() {
        return ByteArrayList.wrap(Arrays.copyOf(values, size));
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
        if (element instanceof Byte b) {
            byte prev = values[index];
            values[index] = b;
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
        if (element instanceof Byte b) {
            if (size == values.length) {
                values = Arrays.copyOf(values, nextCapacity(values.length));
            }
            int tail = size - index;
            if (tail > 0) {
                System.arraycopy(values, index, values, index + 1, tail);
            }
            values[index] = b;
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
        byte prev = values[index];
        int tail = size - index - 1;
        if (tail > 0) {
            System.arraycopy(values, index + 1, values, index, tail);
        }
        size--;
        modCount++;
        return prev;
    }
}
