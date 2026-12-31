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

package net.dv8tion.jda.internal.handle;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.utils.CacheConsumer;
import net.dv8tion.jda.internal.utils.JDALogger;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;

public class EventCache {
    public static final Logger LOG = JDALogger.getLog(EventCache.class);
    /** Sequence difference after which events will be removed from cache */
    public static final long TIMEOUT_AMOUNT = 100;

    private final EnumMap<Type, Long2ObjectMap<List<CacheNode>>> eventCache = new EnumMap<>(Type.class);
    private volatile boolean empty = true;

    public EventCache() {}

    public void timeout(long responseTotal) {
        if (empty) {
            return;
        }
        timeoutSynchronized(responseTotal);
    }

    private synchronized void timeoutSynchronized(long responseTotal) {
        if (eventCache.isEmpty()) {
            this.empty = true;
            return;
        }
        int count = 0;
        var mapIterator = eventCache.entrySet().iterator();
        while (mapIterator.hasNext()) {
            var mapEntry = mapIterator.next();
            Type type = mapEntry.getKey();
            Long2ObjectMap<List<CacheNode>> map = mapEntry.getValue();
            if (map.isEmpty()) {
                mapIterator.remove();
                continue;
            }
            ObjectIterator<Long2ObjectMap.Entry<List<CacheNode>>> iterator =
                    ((Long2ObjectMap.FastEntrySet<List<CacheNode>>) map.long2ObjectEntrySet()).fastIterator();
            while (iterator.hasNext()) {
                Long2ObjectMap.Entry<List<CacheNode>> entry = iterator.next();
                long triggerId = entry.getLongKey();
                List<CacheNode> cache = entry.getValue();
                int write = 0;
                for (int i = 0, len = cache.size(); i < len; i++) {
                    CacheNode node = cache.get(i);
                    if (responseTotal - node.responseTotal > TIMEOUT_AMOUNT) {
                        count++;
                        LOG.trace("Removing type {}/{} from event cache with payload {}", type, triggerId, node.event);
                    } else {
                        if (write != i) {
                            cache.set(write, node);
                        }
                        write++;
                    }
                }
                if (write < cache.size()) {
                    cache.subList(write, cache.size()).clear();
                }
                if (cache.isEmpty()) {
                    iterator.remove();
                }
            }
            if (map.isEmpty()) {
                mapIterator.remove();
            }
        }
        this.empty = eventCache.isEmpty();
        if (count > 0) {
            LOG.debug("Removed {} events from cache that were too old to be recycled", count);
        }
    }

    public synchronized void cache(
            Type type, long triggerId, long responseTotal, DataObject event, CacheConsumer handler) {
        Long2ObjectMap<List<CacheNode>> triggerCache =
                eventCache.computeIfAbsent(type, k -> new Long2ObjectOpenHashMap<>());

        triggerCache
                .computeIfAbsent(triggerId, k -> new ArrayList<>())
                .add(new CacheNode(responseTotal, event, handler));
        this.empty = false;
    }

    private synchronized List<CacheNode> removeSynchronized(Type type, long triggerId) {
        Long2ObjectMap<List<CacheNode>> typeCache = this.eventCache.get(type);
        if (typeCache == null) {
            return null;
        }

        List<CacheNode> items = typeCache.remove(triggerId);
        if (typeCache.isEmpty()) {
            this.eventCache.remove(type);
            this.empty = this.eventCache.isEmpty();
        }
        return items;
    }

    public void playbackCache(Type type, long triggerId) {
        if (empty) {
            return;
        }

        // The events must be replayed without holding the lock of this cache.
        // This is called by the gateway thread as well as rest callbacks,
        // and the handlers can acquire other locks or cache another event.
        List<CacheNode> items = removeSynchronized(type, triggerId);
        if (items != null && !items.isEmpty()) {
            EventCache.LOG.debug(
                    "Replaying {} events from the EventCache for type {} with id: {}", items.size(), type, triggerId);
            for (CacheNode item : items) {
                item.execute();
            }
        }
    }

    public synchronized int size() {
        return (int) eventCache.values().stream()
                .mapToLong(typeMap ->
                        typeMap.values().stream().mapToLong(List::size).sum())
                .sum();
    }

    public synchronized void clear() {
        eventCache.clear();
        this.empty = true;
    }

    public void clear(Type type, long id) {
        if (empty) {
            return;
        }
        List<CacheNode> events = removeSynchronized(type, id);
        if (events != null) {
            LOG.debug("Clearing cache for type {} with ID {} (Size: {})", type, id, events.size());
        }
    }

    public enum Type {
        USER,
        MEMBER,
        GUILD,
        CHANNEL,
        ROLE,
        SOUNDBOARD_SOUND,
        RELATIONSHIP,
        CALL,
        SCHEDULED_EVENT
    }

    private static class CacheNode {
        private final long responseTotal;
        private final DataObject event;
        private final CacheConsumer callback;

        public CacheNode(long responseTotal, DataObject event, CacheConsumer callback) {
            this.responseTotal = responseTotal;
            this.event = event;
            this.callback = callback;
        }

        void execute() {
            callback.execute(responseTotal, event);
        }
    }
}
