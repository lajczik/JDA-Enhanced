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

package net.dv8tion.jda.api.utils.cache;

import it.unimi.dsi.fastutil.objects.Object2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import net.dv8tion.jda.internal.utils.Checks;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * An implementation of a Least-Recently-Used cache.
 * <br>When the cache capacity exceeds the configured maximum, the eldest cache entry is evicted.
 *
 * <p>You can use {@link #unloadUnless(MemberCachePolicy)}, to configure a conditional unloading.
 * If the configured sub-policy evaluates to {@code true}, the member will not be unloaded even when it is an old cache entry.
 *
 * <p>This is implemented using a queue and counter algorithm, to achieve amortized O(1) performance.
 *
 * <p><b>Example</b><br>
 * {@snippet lang = "java":
 * MemberCachePolicy.ONLINE.and( // only cache online members
 *   MemberCachePolicy.lru(1000) // of those online members, track the 1000 most active members
 *     .unloadUnless(MemberCachePolicy.VOICE) // always keep voice members cached regardless of age
 * )
 *}
 *
 * This policy would add online members into the pool of cached members.
 * The cached members are limited to 1000 active members, which are handled by the LRU policy.
 * When the LRU cache exceeds the maximum, it will evict the least recently active member from cache.
 * If the sub-policy, in this case {@link MemberCachePolicy#VOICE}, evaluates to {@code true}, the member is retained in cache.
 * Otherwise, the member is unloaded using {@link Guild#unloadMember(long)}.
 *
 * <p>Note that the LRU policy itself always returns {@code true} for {@link #cacheMember(Member)}, since that makes the member the <b>most recently used</b> instead.
 *
 * @see MemberCachePolicy#lru(int)
 */
public class LRUMemberCachePolicy implements MemberCachePolicy {
    private static final long EPOCH_SECONDS = System.currentTimeMillis() / 1000;

    private final int maxMembers;

    // Low activity members (usage based, trades memory for cpu time)
    private final Object2IntOpenHashMap<Member> counters;
    private final ArrayDeque<MemberNode> queue;

    // High activity members (time based, trades cpu time for memory)
    private Object2IntLinkedOpenHashMap<Member> activeMemberCache;

    private MemberCachePolicy subPolicy;
    private int useActiveMemberCache;

    /**
     * Creates a new instance of the LRU cache policy with the configured maximum capacity.
     *
     * @param  maxMembers
     *         The maximum amount members to cache
     *
     * @throws IllegalArgumentException
     *         If the provided maximum is not positive
     */
    public LRUMemberCachePolicy(int maxMembers) {
        this(maxMembers, MemberCachePolicy.NONE);
    }

    private LRUMemberCachePolicy(int maxMembers, @Nonnull MemberCachePolicy subPolicy) {
        Checks.positive(maxMembers, "Max members");
        Checks.notNull(subPolicy, "MemberCachePolicy");
        this.maxMembers = maxMembers;
        this.counters = new Object2IntOpenHashMap<>(maxMembers);
        this.counters.defaultReturnValue(0);
        this.queue = new ArrayDeque<>(maxMembers);
        this.useActiveMemberCache = Math.max(10, this.maxMembers / 10);
        this.activeMemberCache = new Object2IntLinkedOpenHashMap<>();
        this.activeMemberCache.defaultReturnValue(0);
        this.subPolicy = subPolicy;
    }

    private static int now() {
        return (int) (System.currentTimeMillis() / 1000 - EPOCH_SECONDS);
    }

    /**
     * Configure when to unload a member.
     * <br>The provided policy will prevent a member from being uncached, if the policy returns true.
     * This can be useful to have a pool of least-recently-used members cached,
     * while also keeping members required for certain situations in cache.
     *
     * @param  subPolicy
     *         The policy to decide when to keep members cached, even when they are old cache entries
     *
     * @throws IllegalArgumentException
     *         If the provided policy is null
     *
     * @return The same cache policy instance, with the new sub-policy
     */
    @Nonnull
    public LRUMemberCachePolicy unloadUnless(@Nonnull MemberCachePolicy subPolicy) {
        Checks.notNull(subPolicy, "MemberCachePolicy");
        this.subPolicy = subPolicy;
        return this;
    }

    @Nonnull
    public LRUMemberCachePolicy withActiveMemberCache(boolean enabled) {
        return withActiveMemberCache(enabled ? this.maxMembers / 10 : 0);
    }

    @Nonnull
    public LRUMemberCachePolicy withActiveMemberCache(int activityCount) {
        List<Member> evicted = new ArrayList<>();
        synchronized (this) {
            this.useActiveMemberCache = activityCount;

            // disabled if 0
            if (this.useActiveMemberCache < 1) {
                // Move them all into the low activity cache
                Set<Member> moved = this.activeMemberCache.keySet();

                // Add them in insertion order to the queue,
                // since the insertion order represents oldest to newest
                moved.forEach(member -> {
                    List<Member> unloadable = trackMember(member);
                    if (unloadable != null) {
                        evicted.addAll(unloadable);
                    }
                });
            }

            this.activeMemberCache = new Object2IntLinkedOpenHashMap<>();
            this.activeMemberCache.defaultReturnValue(0);
        }

        unloadMembers(evicted);
        return this;
    }

    @Override
    public boolean cacheMember(@Nonnull Member member) {
        List<Member> evicted;
        synchronized (this) {
            evicted = trackMember(member);
        }
        if (evicted != null) {
            unloadMembers(evicted);
        }
        return true;
    }

    /**
     * Unloads the evicted members, unless the sub-policy keeps them.
     * This must not be called while holding the monitor, because it calls the sub-policy and locks the member cache.
     */
    private void unloadMembers(List<Member> evicted) {
        for (Member member : evicted) {
            if (!this.subPolicy.cacheMember(member) && !isTracked(member)) {
                member.getGuild().unloadMember(member.getIdLong());
            }
        }
    }

    // Another thread could have used the member again after we evicted it
    private synchronized boolean isTracked(Member member) {
        return this.counters.containsKey(member) || this.activeMemberCache.containsKey(member);
    }

    /**
     * Marks the member as most recently used.
     *
     * @return The members which were evicted by this, or null
     */
    @Nullable
    private List<Member> trackMember(Member member) {
        if (this.useActiveMemberCache > 0 && this.activeMemberCache.containsKey(member)) {
            // If the active member cache already tracks this member, update their timestamp and LRU position
            this.activeMemberCache.putAndMoveToLast(member, now());
            return null;
        }

        int currentCount = this.counters.addTo(member, 1) + 1;

        if (this.useActiveMemberCache > 0 && currentCount > this.useActiveMemberCache) {
            // Promote member to high-activity cache if they exceed threshold
            // This step has O(n) time complexity because it needs to iterate the entire queue
            // Worst-case: 10 x maxMembers operations
            this.queue.removeIf((node) -> member.equals(node.member));
            this.counters.removeInt(member);
            this.activeMemberCache.putAndMoveToLast(member, now());
            return null;
        }

        // Otherwise use the queue, which has O(1) time complexity
        this.queue.add(new MemberNode(member));

        List<Member> evicted = evictOldest(member);
        trimQueue();

        return evicted;
    }

    /**
     * Removes the head of the queue, with a counter equal to 1.
     *
     * <p>The newest member is only added to the member cache after this returns, so it must never be evicted here.
     */
    @Nullable
    private List<Member> evictOldest(Member newest) {
        List<Member> evicted = null;
        while (this.counters.size() + this.activeMemberCache.size() > this.maxMembers) {
            Member unloadable = null;
            Member oldestActiveKey = this.activeMemberCache.isEmpty() ? null : this.activeMemberCache.firstKey();
            int oldestActiveVal =
                    oldestActiveKey != null ? this.activeMemberCache.getInt(oldestActiveKey) : Integer.MAX_VALUE;

            MemberNode removed = this.queue.poll();
            if (removed == null && oldestActiveKey == null) {
                break;
            }
            if (removed == null
                    || (oldestActiveKey != null
                            && (oldestActiveVal < removed.insertionTime() || newest.equals(removed.member())))) {
                this.activeMemberCache.removeFirstInt();
                unloadable = oldestActiveKey;
                if (removed != null) {
                    this.queue.addFirst(removed);
                }
            } else {
                if (this.counters.getInt(removed.member()) <= 1) {
                    this.counters.removeInt(removed.member());
                    unloadable = removed.member();
                } else {
                    this.counters.addTo(removed.member(), -1);
                }
            }

            if (unloadable != null) {
                if (evicted == null) {
                    evicted = new ArrayList<>(1);
                }
                evicted.add(unloadable);
            }
        }
        return evicted;
    }

    /**
     * Trims the queue by removing all elements with a count higher than 1.
     */
    private void trimQueue() {
        while (!this.queue.isEmpty()) {
            MemberNode head = this.queue.peek();
            if (this.counters.getInt(head.member()) > 1) {
                this.counters.addTo(head.member(), -1);
                this.queue.poll();
            } else {
                break;
            }
        }
    }

    private record MemberNode(int insertionTime, Member member) {
        private MemberNode(Member member) {
            this(now(), member);
        }
    }
}
