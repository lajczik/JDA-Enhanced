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

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

/**
 * Hash map with a lookup that tolerates concurrent modification.
 *
 * <p>The result of {@link #tryGet(long)} is only meaningful,
 * if the caller verifies that the map was not modified during the call.
 */
final class OptimisticLong2ObjectMap<T> extends Long2ObjectOpenHashMap<T> {
    /** Returned when the map can't be read consistently without a lock */
    static final Object RETRY = new Object();

    OptimisticLong2ObjectMap(int expected) {
        super(expected);
    }

    /**
     * Same probing as {@link #get(long)}, but never throws or loops forever when another thread changes the map.
     */
    Object tryGet(long id) {
        // The arrays are replaced one after another by rehashing, so both can be from a different map size.
        // They can even be null, when the map itself was just created.
        long[] keys = this.key;
        Object[] values = this.value;
        if (id == 0L || keys == null || values == null || keys.length != values.length) {
            return RETRY;
        }

        // There is one additional slot at the end of the arrays for the key 0
        int mask = keys.length - 2;
        int pos = (int) HashCommon.mix(id) & mask;
        for (int i = 0; i <= mask; i++) {
            long current = keys[pos];
            if (current == id) {
                return values[pos];
            }
            if (current == 0L) {
                return null;
            }
            pos = (pos + 1) & mask;
        }
        return RETRY;
    }
}
