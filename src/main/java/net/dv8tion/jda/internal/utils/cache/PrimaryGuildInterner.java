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

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.dv8tion.jda.api.entities.User;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.Objects;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Two-tier interner for immutable {@link User.PrimaryGuild} instances:
 * <ul>
 *     <li><b>L1:</b> lock-free 2-way MRU array (1024 buckets &times; 2 slots = 2048 hot entries, ~8 KB)
 *         for zero-allocation hot lookups without touching maps or weak references.</li>
 *     <li><b>L2:</b> 16-stripe fastutil {@link Long2ObjectOpenHashMap} storing {@link WeakReference} entries
 *         keyed by primitive {@code long} (zero {@code Long} boxing, zero map node objects) with lazy
 *         {@link ReferenceQueue} reclamation and automatic table trimming after GC eviction.</li>
 * </ul>
 */
public final class PrimaryGuildInterner {
    private static final int L1_BUCKETS = 1024;
    private static final int L1_MASK = L1_BUCKETS - 1;
    private static final int STRIPE_COUNT = 16;
    private static final int STRIPE_MASK = STRIPE_COUNT - 1;
    private static final int DRAIN_BUDGET = 16;

    // User.PrimaryGuild has only final fields, so racy publication into L1 arrays is JMM-safe.
    private static final User.PrimaryGuild[] L1_SLOT0 = new User.PrimaryGuild[L1_BUCKETS];
    private static final User.PrimaryGuild[] L1_SLOT1 = new User.PrimaryGuild[L1_BUCKETS];

    private static final ReferenceQueue<User.PrimaryGuild> QUEUE = new ReferenceQueue<>();
    private static final L2Stripe[] STRIPES = new L2Stripe[STRIPE_COUNT];

    static {
        for (int i = 0; i < STRIPE_COUNT; i++) {
            STRIPES[i] = new L2Stripe();
        }
    }

    private PrimaryGuildInterner() {}

    @Nonnull
    public static User.PrimaryGuild intern(
            long guildId, boolean identityEnabled, @Nullable String tag, @Nullable String badge) {
        long key = identityEnabled ? guildId : ~guildId;
        int mixed = mix32(key);
        int bucket = mixed & L1_MASK;

        User.PrimaryGuild s0 = L1_SLOT0[bucket];
        if (matches(s0, guildId, identityEnabled, tag, badge)) {
            return s0;
        }
        User.PrimaryGuild s1 = L1_SLOT1[bucket];
        if (matches(s1, guildId, identityEnabled, tag, badge)) {
            // Promote to MRU slot 0
            L1_SLOT0[bucket] = s1;
            L1_SLOT1[bucket] = s0;
            return s1;
        }

        // L1 miss -> check striped L2 fastutil weak interner
        drainStaleEntries();
        L2Stripe stripe = STRIPES[(mixed >>> 10) & STRIPE_MASK];
        User.PrimaryGuild resolved = stripe.intern(key, guildId, identityEnabled, tag, badge);
        promoteL1(bucket, s0, resolved);
        return resolved;
    }

    public static void clear() {
        Arrays.fill(L1_SLOT0, null);
        Arrays.fill(L1_SLOT1, null);
        for (L2Stripe stripe : STRIPES) {
            stripe.clear();
        }
        while (QUEUE.poll() != null) {
            // drain
        }
    }

    public static int getL2Size() {
        drainStaleEntries();
        int total = 0;
        for (L2Stripe stripe : STRIPES) {
            total += stripe.size();
        }
        return total;
    }

    private static void promoteL1(int bucket, @Nullable User.PrimaryGuild prevSlot0, @Nonnull User.PrimaryGuild entry) {
        L1_SLOT1[bucket] = prevSlot0;
        L1_SLOT0[bucket] = entry;
    }

    private static int mix32(long key) {
        int h = (int) (key ^ (key >>> 32));
        return h ^ (h >>> 16);
    }

    private static boolean matches(
            @Nullable User.PrimaryGuild candidate,
            long guildId,
            boolean identityEnabled,
            @Nullable String tag,
            @Nullable String badge) {
        return candidate != null
                && candidate.getIdLong() == guildId
                && candidate.isIdentityEnabled() == identityEnabled
                && Objects.equals(candidate.getTag(), tag)
                && Objects.equals(candidate.getBadgeHash(), badge);
    }

    private static void drainStaleEntries() {
        int remaining = DRAIN_BUDGET;
        WeakEntry stale;
        while (remaining-- > 0 && (stale = (WeakEntry) QUEUE.poll()) != null) {
            int stripeIdx = (mix32(stale.key) >>> 10) & STRIPE_MASK;
            STRIPES[stripeIdx].removeIfExact(stale.key, stale);
        }
    }

    private static final class L2Stripe {
        private static final int MIN_CAPACITY = 16;
        private static final int TRIM_THRESHOLD = 128;

        private final Long2ObjectOpenHashMap<WeakEntry> map = new Long2ObjectOpenHashMap<>(MIN_CAPACITY, 0.75f);
        private int highWaterSize = MIN_CAPACITY;

        synchronized User.PrimaryGuild intern(
                long key, long guildId, boolean identityEnabled, @Nullable String tag, @Nullable String badge) {
            WeakEntry curEntry = map.get(key);
            if (curEntry != null) {
                User.PrimaryGuild cur = curEntry.get();
                if (matches(cur, guildId, identityEnabled, tag, badge)) {
                    return cur;
                }
            }
            User.PrimaryGuild created = new User.PrimaryGuild(guildId, identityEnabled, tag, badge);
            map.put(key, new WeakEntry(key, created, QUEUE));
            int sz = map.size();
            if (sz > highWaterSize) {
                highWaterSize = sz;
            }
            return created;
        }

        synchronized void removeIfExact(long key, WeakEntry expected) {
            if (map.get(key) == expected) {
                map.remove(key);
                int sz = map.size();
                if (highWaterSize >= TRIM_THRESHOLD && sz <= (highWaterSize >>> 2)) {
                    int target = Math.max(MIN_CAPACITY, sz);
                    map.trim(target);
                    highWaterSize = target;
                }
            }
        }

        synchronized void clear() {
            map.clear();
            map.trim(MIN_CAPACITY);
            highWaterSize = MIN_CAPACITY;
        }

        synchronized int size() {
            return map.size();
        }
    }

    private static final class WeakEntry extends WeakReference<User.PrimaryGuild> {
        final long key;

        WeakEntry(long key, User.PrimaryGuild value, ReferenceQueue<User.PrimaryGuild> queue) {
            super(value, queue);
            this.key = key;
        }
    }
}
