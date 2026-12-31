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

import it.unimi.dsi.fastutil.longs.AbstractLong2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectSet;

import java.util.Map;

import javax.annotation.Nonnull;

/**
 * Thread-safe map which copies its content on every write, so reads never need a lock.
 *
 * <p>This is only suitable for small maps, which are rarely changed. The views and iterators are read-only snapshots.
 */
public final class CopyOnWriteLong2ObjectMap<V> extends AbstractLong2ObjectMap<V> {
    private static final long serialVersionUID = 1L;

    // The published map is never modified
    private volatile Long2ObjectOpenHashMap<V> snapshot = new Long2ObjectOpenHashMap<>(0);

    /**
     * The current content. This is not updated by later writes and must not be modified.
     */
    @Nonnull
    public Long2ObjectMap<V> snapshot() {
        return snapshot;
    }

    @Override
    public V get(long key) {
        return snapshot.get(key);
    }

    @Override
    public boolean containsKey(long key) {
        return snapshot.containsKey(key);
    }

    @Override
    public int size() {
        return snapshot.size();
    }

    @Override
    public synchronized V put(long key, V value) {
        Long2ObjectOpenHashMap<V> copy = snapshot.clone();
        V previous = copy.put(key, value);
        snapshot = copy;
        return previous;
    }

    @Override
    public synchronized void putAll(@Nonnull Map<? extends Long, ? extends V> map) {
        if (map.isEmpty()) {
            return;
        }
        Long2ObjectOpenHashMap<V> copy = snapshot.clone();
        copy.putAll(map);
        snapshot = copy;
    }

    @Override
    public synchronized V remove(long key) {
        Long2ObjectOpenHashMap<V> current = snapshot;
        if (!current.containsKey(key)) {
            return null;
        }
        Long2ObjectOpenHashMap<V> copy = current.clone();
        V previous = copy.remove(key);
        snapshot = copy;
        return previous;
    }

    @Override
    public synchronized void clear() {
        snapshot = new Long2ObjectOpenHashMap<>(0);
    }

    @Nonnull
    @Override
    public ObjectSet<Long2ObjectMap.Entry<V>> long2ObjectEntrySet() {
        return Long2ObjectMaps.unmodifiable(snapshot).long2ObjectEntrySet();
    }

    @Nonnull
    @Override
    public LongSet keySet() {
        return Long2ObjectMaps.unmodifiable(snapshot).keySet();
    }

    @Nonnull
    @Override
    public ObjectCollection<V> values() {
        return Long2ObjectMaps.unmodifiable(snapshot).values();
    }
}
