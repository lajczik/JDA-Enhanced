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

import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.util.AbstractList;
import java.util.List;
import java.util.RandomAccess;

/**
 * Shared base for primitive-backed {@link List} implementations that store homogeneous primitive
 * values unboxed and promote transparently to an {@link ObjectArrayList} on mixed-type mutation.
 */
public abstract sealed class AbstractCompactList extends AbstractList<Object> implements RandomAccess
        permits CompactIntList, CompactLongList, CompactDoubleList, CompactByteList {
    protected int size;
    protected List<Object> boxedFallback;

    AbstractCompactList(int size) {
        this.size = size;
    }

    public final boolean hasPrimitives() {
        return boxedFallback == null;
    }

    public abstract int getIntPrimitive(int index);

    public abstract long getLongPrimitive(int index);

    public abstract double getDoublePrimitive(int index);

    public abstract AbstractCompactList copyCompact();

    protected abstract void copyPrimitivesTo(List<Object> target, int count);

    protected abstract void clearPrimitiveBacking();

    protected final List<Object> promoteToBoxed() {
        List<Object> list = boxedFallback;
        if (list == null) {
            list = new ObjectArrayList<>(Math.max(size, 4));
            copyPrimitivesTo(list, size);
            boxedFallback = list;
            clearPrimitiveBacking();
        }
        return list;
    }

    protected static int nextCapacity(int currentLength) {
        return currentLength == 0 ? 4 : currentLength + (currentLength >> 1) + 1;
    }

    @Override
    public final int size() {
        return boxedFallback != null ? boxedFallback.size() : size;
    }

    @Override
    public final void clear() {
        if (boxedFallback != null) {
            boxedFallback.clear();
        } else {
            size = 0;
        }
        modCount++;
    }
}
