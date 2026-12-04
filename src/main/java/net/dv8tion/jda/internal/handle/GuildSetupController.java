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
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.events.guild.GuildTimeoutEvent;
import net.dv8tion.jda.api.events.guild.UnavailableGuildLeaveEvent;
import net.dv8tion.jda.api.utils.MiscUtil;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.entities.GuildImpl;
import net.dv8tion.jda.internal.requests.MemberChunkManager;
import net.dv8tion.jda.internal.requests.WebSocketClient;
import net.dv8tion.jda.internal.utils.JDALogger;
import net.dv8tion.jda.internal.utils.UnlockHook;
import net.dv8tion.jda.internal.utils.cache.SnowflakeCacheViewImpl;
import org.slf4j.Logger;

import java.util.*;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

import javax.annotation.Nullable;

@SuppressWarnings("WeakerAccess")
public class GuildSetupController {
    protected static final Logger log = JDALogger.getLog(GuildSetupController.class);

    private static final long timeoutDuration = 75; // seconds
    private static final int timeoutThreshold = 60; // Half of 120 rate limit

    private final JDAImpl api;
    private final ReentrantLock stateLock = new ReentrantLock();
    private final Long2ObjectMap<GuildSetupNode> setupNodes = new Long2ObjectOpenHashMap<>();
    private final LongSet chunkingGuilds = new LongOpenHashSet();
    private final LongSet unavailableGuilds = new LongOpenHashSet();
    private final Long2ObjectMap<GuildImpl> cachedGuilds = new Long2ObjectOpenHashMap<>();
    private volatile boolean hasSetupNodes;
    private volatile boolean hasUnavailableGuilds;
    protected StatusListener listener =
            (id, oldStatus, newStatus) -> log.trace("[{}] Updated status {}->{}", id, oldStatus, newStatus);
    // TODO: Rewrite this incompleteCount system to just rely on the state of each
    // node
    private int incompleteCount = 0;
    private Future<?> timeoutHandle;

    public GuildSetupController(JDAImpl api) {
        this.api = api;
    }

    JDAImpl getJDA() {
        return api;
    }

    void addGuildForChunking(long id, boolean join) {
        log.trace("Adding guild for chunking ID: {}", id);
        boolean sendImmediately = false;
        boolean tryChunk = false;
        stateLock.lock();
        try {
            if (join || incompleteCount <= 0) {
                if (incompleteCount <= 0) {
                    sendImmediately = true;
                } else {
                    incompleteCount++;
                }
            }
            if (!sendImmediately) {
                chunkingGuilds.add(id);
                tryChunk = true;
            }
        } finally {
            stateLock.unlock();
        }
        if (tryChunk) {
            tryChunking();
        }
        if (sendImmediately) {
            // this happens during runtime -> chunk right away
            sendChunkRequest(id);
        }
    }

    private void syncTrackingFlagsLocked() {
        this.hasSetupNodes = !setupNodes.isEmpty();
        this.hasUnavailableGuilds = !unavailableGuilds.isEmpty();
    }

    public boolean hasUnavailableGuilds() {
        return hasUnavailableGuilds;
    }

    void remove(long id) {
        stateLock.lock();
        try {
            unavailableGuilds.remove(id);
            setupNodes.remove(id);
            chunkingGuilds.remove(id);
            syncTrackingFlagsLocked();
        } finally {
            stateLock.unlock();
        }
        checkReady();
    }

    public void ready(long id) {
        stateLock.lock();
        try {
            unavailableGuilds.remove(id);
            setupNodes.remove(id);
            chunkingGuilds.remove(id);
            incompleteCount--;
            syncTrackingFlagsLocked();
        } finally {
            stateLock.unlock();
        }
        checkReady();
    }

    // Check if we can send a ready event
    private void checkReady() {
        WebSocketClient client = getJDA().getClient();
        boolean fireReady = false;
        stateLock.lock();
        try {
            // If no guilds are marked as incomplete we can fire a ready
            if (incompleteCount < 1 && !client.isReady()) {
                if (timeoutHandle != null) {
                    timeoutHandle.cancel(false);
                }
                timeoutHandle = null;
                fireReady = true;
            } else if (incompleteCount <= timeoutThreshold) {
                startTimeout(); // try to timeout the other guilds
            }
        } finally {
            stateLock.unlock();
        }
        if (fireReady) {
            client.ready();
        }
    }

    public boolean setIncompleteCount(int count) {
        stateLock.lock();
        try {
            this.incompleteCount = count;
            log.debug("Setting incomplete count to {}", incompleteCount);
        } finally {
            stateLock.unlock();
        }
        checkReady();
        return count != 0;
    }

    public void onReady(long id, DataObject obj) {
        log.trace("Adding id to setup cache {}", id);
        GuildSetupNode node = new GuildSetupNode(id, this, GuildSetupNode.Type.INIT);
        stateLock.lock();
        try {
            setupNodes.put(id, node);
            this.hasSetupNodes = true;
        } finally {
            stateLock.unlock();
        }
        node.handleReady(obj);
        if (node.markedUnavailable) {
            stateLock.lock();
            try {
                incompleteCount--;
            } finally {
                stateLock.unlock();
            }
            tryChunking();
        }
    }

    public void onCreate(long id, DataObject obj) {
        boolean available = obj.isNull("unavailable") || !obj.getBoolean("unavailable");
        log.trace("Received guild create for id: {} available: {}", id, available);

        GuildSetupNode node;
        stateLock.lock();
        try {
            if (available && unavailableGuilds.contains(id) && !setupNodes.containsKey(id)) {
                // Guild was unavailable for a moment, its back now so initialize it again!
                unavailableGuilds.remove(id);
                setupNodes.put(id, new GuildSetupNode(id, this, GuildSetupNode.Type.AVAILABLE));
            }

            node = setupNodes.get(id);
            if (node == null) {
                // this is a join event
                node = new GuildSetupNode(id, this, GuildSetupNode.Type.JOIN);
                setupNodes.put(id, node);
                // do not increment incomplete counter, it is only relevant to init guilds
            } else if (node.markedUnavailable && available && incompleteCount > 0) {
                // Looks like this guild decided to become available again during startup
                // that means we can now consider it for ReadyEvent status again!
                incompleteCount++;
            }
            syncTrackingFlagsLocked();
        } finally {
            stateLock.unlock();
        }
        node.handleCreate(obj);
    }

    public boolean onDelete(long id, DataObject obj) {
        boolean available = obj.isNull("unavailable") || !obj.getBoolean("unavailable");
        if (available) {
            boolean wasUnavailable;
            GuildImpl cached = null;
            stateLock.lock();
            try {
                wasUnavailable = unavailableGuilds.contains(id);
                if (wasUnavailable) {
                    log.debug("Leaving unavailable guild with id {}", id);
                    unavailableGuilds.remove(id);
                    setupNodes.remove(id);
                    chunkingGuilds.remove(id);
                    cached = cachedGuilds.remove(id);
                    syncTrackingFlagsLocked();
                }
            } finally {
                stateLock.unlock();
            }
            if (wasUnavailable) {
                checkReady();
                if (cached != null) {
                    cached.detach();
                }
                api.getEventManager().handle(new UnavailableGuildLeaveEvent(api, api.getResponseTotal(), id));
                return true;
            }
        }

        GuildSetupNode node = getSetupNodeById(id);
        if (node == null) {
            return false;
        }
        log.debug("Received guild delete for id: {} available: {}", id, available);
        if (!available) {
            // The guild is currently unavailable and should be ignored for chunking
            // requests
            stateLock.lock();
            try {
                if (!node.markedUnavailable) {
                    node.markedUnavailable = true; // this prevents repeated decrements from duplicate events
                    if (incompleteCount > 0) {
                        // Allow other guilds to start chunking
                        chunkingGuilds.remove(id);
                        incompleteCount--;
                    }
                }
            } finally {
                stateLock.unlock();
            }
            node.reset();
            log.debug("Updated incompleteCount to {}", getIncompleteCount());
            checkReady();
        } else {
            // This guild was deleted
            node.cleanup(); // clear EventCache
            GuildImpl cached;
            stateLock.lock();
            try {
                cached = cachedGuilds.remove(id);
                unavailableGuilds.remove(id);
                setupNodes.remove(id);
                chunkingGuilds.remove(id);
                if (!(node.isJoin() && !node.requestedChunk)) {
                    incompleteCount--;
                }
                syncTrackingFlagsLocked();
            } finally {
                stateLock.unlock();
            }
            if (cached != null) {
                cached.detach();
            }
            api.getEventManager().handle(new UnavailableGuildLeaveEvent(api, api.getResponseTotal(), id));
            log.debug("Updated incompleteCount to {}", getIncompleteCount());
            checkReady();
        }
        return true;
    }

    public void onMemberChunk(long id, DataObject chunk) {
        DataArray members = chunk.getArray("members");
        int index = chunk.getInt("chunk_index");
        int count = chunk.getInt("chunk_count");
        log.debug("Received member chunk for guild id: {} size: {} index: {}/{}", id, members.length(), index, count);
        GuildSetupNode node = getSetupNodeById(id);
        if (node != null) {
            node.handleMemberChunk(MemberChunkManager.isLastChunk(chunk), members);
        }
    }

    public boolean onAddMember(long id, DataObject member) {
        GuildSetupNode node = getSetupNodeById(id);
        if (node == null) {
            return false;
        }
        log.debug("Received GUILD_MEMBER_ADD during setup, adding member to guild. GuildID: {}", id);
        node.handleAddMember(member);
        return true;
    }

    public boolean onRemoveMember(long id, DataObject member) {
        GuildSetupNode node = getSetupNodeById(id);
        if (node == null) {
            return false;
        }
        log.debug("Received GUILD_MEMBER_REMOVE during setup, removing member from guild. GuildID: {}", id);
        node.handleRemoveMember(member);
        return true;
    }

    public void onSync(long id, DataObject obj) {
        GuildSetupNode node = getSetupNodeById(id);
        if (node != null) {
            node.handleSync(obj);
        }
    }

    public boolean isLocked(long id) {
        if (!hasSetupNodes || id == 0L) {
            return false;
        }
        stateLock.lock();
        try {
            return setupNodes.containsKey(id);
        } finally {
            stateLock.unlock();
        }
    }

    public boolean isUnavailable(long id) {
        if (!hasUnavailableGuilds || id == 0L) {
            return false;
        }
        stateLock.lock();
        try {
            return unavailableGuilds.contains(id);
        } finally {
            stateLock.unlock();
        }
    }

    public boolean isKnown(long id) {
        if (!hasSetupNodes && !hasUnavailableGuilds) {
            return false;
        }
        stateLock.lock();
        try {
            // Whether we know this guild at all
            return setupNodes.containsKey(id) || unavailableGuilds.contains(id);
        } finally {
            stateLock.unlock();
        }
    }

    public void cacheEvent(long guildId, DataObject event) {
        GuildSetupNode node = getSetupNodeById(guildId);
        if (node != null) {
            node.cacheEvent(event);
        } else {
            log.warn("Attempted to cache event for a guild that is not locked. {}", event, new IllegalStateException());
        }
    }

    public void clearCache() {
        List<GuildImpl> toDetach;
        stateLock.lock();
        try {
            setupNodes.clear();
            chunkingGuilds.clear();
            unavailableGuilds.clear();
            syncTrackingFlagsLocked();
            incompleteCount = 0;
            if (timeoutHandle != null) {
                timeoutHandle.cancel(false);
                timeoutHandle = null;
            }
            if (cachedGuilds.isEmpty()) {
                toDetach = List.of();
            } else {
                toDetach = new ArrayList<>(cachedGuilds.values());
                cachedGuilds.clear();
            }
        } finally {
            stateLock.unlock();
        }
        toDetach.forEach(GuildImpl::detach);
    }

    public void clearReloadCandidates() {
        List<GuildImpl> toDetach;
        stateLock.lock();
        try {
            if (cachedGuilds.isEmpty()) {
                return;
            }
            toDetach = new ArrayList<>(cachedGuilds.values());
            cachedGuilds.clear();
        } finally {
            stateLock.unlock();
        }
        toDetach.forEach(GuildImpl::detach);
    }

    public void close() {
        stateLock.lock();
        try {
            if (timeoutHandle != null) {
                timeoutHandle.cancel(false);
            }
            timeoutHandle = null;
        } finally {
            stateLock.unlock();
        }
    }

    @SuppressWarnings("ReferenceEquality")
    public boolean containsMember(long userId, @Nullable GuildSetupNode excludedNode) {
        List<GuildSetupNode> snapshot;
        stateLock.lock();
        try {
            if (setupNodes.isEmpty()) {
                return false;
            }
            snapshot = new ArrayList<>(setupNodes.values());
        } finally {
            stateLock.unlock();
        }
        for (GuildSetupNode node : snapshot) {
            if (node != excludedNode && node.containsMember(userId)) {
                return true;
            }
        }
        return false;
    }

    public LongSet getUnavailableGuilds() {
        stateLock.lock();
        try {
            return new LongOpenHashSet(unavailableGuilds);
        } finally {
            stateLock.unlock();
        }
    }

    public Set<GuildSetupNode> getSetupNodes() {
        stateLock.lock();
        try {
            return new HashSet<>(setupNodes.values());
        } finally {
            stateLock.unlock();
        }
    }

    public Set<GuildSetupNode> getSetupNodes(Status status) {
        return getSetupNodes().stream().filter((node) -> node.status == status).collect(Collectors.toSet());
    }

    public GuildSetupNode getSetupNodeById(long id) {
        stateLock.lock();
        try {
            return setupNodes.get(id);
        } finally {
            stateLock.unlock();
        }
    }

    public GuildSetupNode getSetupNodeById(String id) {
        return getSetupNodeById(MiscUtil.parseSnowflake(id));
    }

    public void setStatusListener(StatusListener listener) {
        this.listener = Objects.requireNonNull(listener);
    }

    // Chunking

    int getIncompleteCount() {
        stateLock.lock();
        try {
            return incompleteCount;
        } finally {
            stateLock.unlock();
        }
    }

    int getChunkingCount() {
        stateLock.lock();
        try {
            return chunkingGuilds.size();
        } finally {
            stateLock.unlock();
        }
    }

    void sendChunkRequest(Object obj) {
        log.debug("Sending chunking requests for {} guilds", obj instanceof DataArray ? ((DataArray) obj).length() : 1);

        getJDA().getClient()
                .sendChunkRequest(
                        DataObject.empty().put("guild_id", obj).put("query", "").put("limit", 0));
    }

    private void tryChunking() {
        long[] ids;
        stateLock.lock();
        try {
            if (chunkingGuilds.isEmpty()) {
                return;
            }
            ids = chunkingGuilds.toLongArray();
            chunkingGuilds.clear();
        } finally {
            stateLock.unlock();
        }
        for (long id : ids) {
            sendChunkRequest(id);
        }
    }

    private void startTimeout() {
        if (timeoutHandle != null || incompleteCount < 1) { // We don't need to start a timeout for 0 guilds
            return;
        }

        log.debug("Starting {} second timeout for {} guilds", timeoutDuration, incompleteCount);
        timeoutHandle = getJDA().getGatewayPool().schedule(this::onTimeout, timeoutDuration, TimeUnit.SECONDS);
    }

    public void onUnavailable(GuildImpl guild) {
        if (guild != null) {
            int total;
            stateLock.lock();
            try {
                unavailableGuilds.add(guild.getIdLong());
                cachedGuilds.put(guild.getIdLong(), guild);
                total = unavailableGuilds.size();
                this.hasUnavailableGuilds = true;
            } finally {
                stateLock.unlock();
            }
            log.debug("Guild with id {} is now marked unavailable. Total: {}", guild.getIdLong(), total);
        }
    }

    public void onUnavailable(long id) {
        int total;
        stateLock.lock();
        try {
            unavailableGuilds.add(id);
            total = unavailableGuilds.size();
            this.hasUnavailableGuilds = true;
        } finally {
            stateLock.unlock();
        }
        log.debug("Guild with id {} is now marked unavailable. Total: {}", id, total);
    }

    public void cacheGuildsOnInvalidate(SnowflakeCacheViewImpl<Guild> guildView) {
        int total;
        try (UnlockHook hook = guildView.readLock()) {
            stateLock.lock();
            try {
                guildView.forEach(guild -> {
                    if (guild instanceof GuildImpl) {
                        cachedGuilds.put(guild.getIdLong(), (GuildImpl) guild);
                    }
                });
                total = cachedGuilds.size();
            } finally {
                stateLock.unlock();
            }
        }
        log.debug("Cached {} guilds during session invalidate for in-place reload", total);
    }

    public GuildImpl takeCachedGuild(long id) {
        stateLock.lock();
        try {
            return cachedGuilds.remove(id);
        } finally {
            stateLock.unlock();
        }
    }

    public void onTimeout() {
        long[] timedOutIds;
        int currentIncomplete;
        stateLock.lock();
        try {
            if (incompleteCount < 1) {
                return;
            }
            currentIncomplete = incompleteCount;
            timedOutIds = new long[setupNodes.size()];
            int idx = 0;
            ObjectIterator<GuildSetupNode> iterator = setupNodes.values().iterator();
            while (iterator.hasNext()) {
                GuildSetupNode node = iterator.next();
                iterator.remove();
                long guildId = node.getIdLong();
                unavailableGuilds.add(guildId);
                timedOutIds[idx++] = guildId;
            }
            if (idx < timedOutIds.length) {
                timedOutIds = Arrays.copyOf(timedOutIds, idx);
            }
            incompleteCount = 0;
            syncTrackingFlagsLocked();
        } finally {
            stateLock.unlock();
        }
        log.warn("Automatically marking {} guilds as unavailable due to timeout!", currentIncomplete);
        for (long guildId : timedOutIds) {
            // Inform users that the guild timed out
            getJDA().handleEvent(new GuildTimeoutEvent(getJDA(), guildId));
        }
        checkReady();
    }

    public enum Status {
        INIT,
        CHUNKING,
        BUILDING,
        READY,
        UNAVAILABLE,
        REMOVED
    }

    @FunctionalInterface
    public interface StatusListener {
        void onStatusChange(long guildId, Status oldStatus, Status newStatus);
    }
}
