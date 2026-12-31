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

package net.dv8tion.jda.test.entities;

import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.ISnowflake;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import net.dv8tion.jda.api.utils.cache.LRUMemberCachePolicy;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.entities.GuildImpl;
import net.dv8tion.jda.internal.entities.SelfUserImpl;
import net.dv8tion.jda.internal.handle.EventCache;
import net.dv8tion.jda.internal.handle.GuildMembersChunkHandler;
import net.dv8tion.jda.internal.requests.MemberChunkManager;
import net.dv8tion.jda.internal.requests.WebSocketClient;
import net.dv8tion.jda.internal.utils.UnlockHook;
import net.dv8tion.jda.internal.utils.cache.SnowflakeCacheViewImpl;
import net.dv8tion.jda.test.IntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class MemberChunkCacheTest extends IntegrationTest {
    private static final long GUILD_ID = 125227483518861312L;

    private final SnowflakeCacheViewImpl<User> users = new SnowflakeCacheViewImpl<>(User.class, User::getName);
    private final SnowflakeCacheViewImpl<Guild> guilds = new SnowflakeCacheViewImpl<>(Guild.class, Guild::getName);
    private GuildImpl guild;
    private MemberCachePolicy policy;

    @BeforeEach
    void setupCaches() {
        when(jda.getCacheFlags()).thenReturn(EnumSet.of(CacheFlag.ONLINE_STATUS));
        when(jda.isCacheFlagSet(any())).thenReturn(true);
        when(jda.getSelfUser()).thenReturn(new SelfUserImpl(1L, jda));
        when(jda.getUsersView()).thenReturn(users);
        when(jda.getUserById(anyLong())).thenAnswer(call -> users.get(call.getArgument(0, Long.class)));
        when(jda.getGuildsView()).thenReturn(guilds);
        when(jda.getEventCache()).thenReturn(new EventCache());
        when(jda.getGuildById(anyLong())).thenAnswer(call -> guilds.get(call.getArgument(0, Long.class)));
        when(jda.cacheMember(any())).thenAnswer(call -> policy.cacheMember(call.getArgument(0)));
        when(jda.hasAnyMutualGuild(anyLong()))
                .thenAnswer(call -> guild.getMembersView().get(call.getArgument(0, Long.class)) != null);
        WebSocketClient client = mock(WebSocketClient.class);
        when(client.getChunkManager()).thenReturn(mock(MemberChunkManager.class));
        when(jda.getClient()).thenReturn(client);

        guild = new GuildImpl(jda, GUILD_ID);
        try (UnlockHook hook = guilds.writeLock()) {
            guilds.getMap().put(GUILD_ID, guild);
        }
    }

    private void receiveChunk(long... userIds) {
        DataArray members = DataArray.empty();
        DataArray presences = DataArray.empty();
        for (long id : userIds) {
            DataObject user = DataObject.empty()
                    .put("id", Long.toUnsignedString(id))
                    .put("username", "user" + id)
                    .put("discriminator", "0");
            members.add(DataObject.empty().put("user", user).put("roles", DataArray.empty()));
            presences.add(DataObject.empty()
                    .put("user", DataObject.empty().put("id", Long.toUnsignedString(id)))
                    .put("status", "online")
                    .put("activities", DataArray.empty()));
        }
        DataObject chunk = DataObject.empty()
                .put("guild_id", GUILD_ID)
                .put("chunk_index", 0)
                .put("chunk_count", 1)
                .put("members", members)
                .put("presences", presences);
        new GuildMembersChunkHandler(jda).handle(1L, DataObject.empty().put("d", chunk));
    }

    private void assertCached(Long... userIds) {
        assertThat(guild.getMembersView().asList().stream().map(ISnowflake::getIdLong))
                .as("Members")
                .containsExactlyInAnyOrder(userIds);
        assertThat(users.asList().stream().map(ISnowflake::getIdLong))
                .as("Users")
                .containsExactlyInAnyOrder(userIds);
        assertThat(guild.getPresenceView().keySet()).as("Presences").containsExactlyInAnyOrder(userIds);
    }

    @Test
    void membersEvictedWithinTheChunkAreNotCached() {
        policy = MemberCachePolicy.lru(2);
        receiveChunk(10L, 11L, 12L, 13L, 14L);
        assertCached(13L, 14L);
        receiveChunk(15L, 16L, 17L);
        assertCached(16L, 17L);
    }

    @Test
    void subPolicyStillKeepsEvictedMembers() {
        policy = MemberCachePolicy.lru(1).unloadUnless(member -> member.getIdLong() == 10L);
        receiveChunk(10L, 11L, 12L);
        assertCached(10L, 12L);
    }

    @Test
    void rejectedMembersAreRemoved() {
        policy = MemberCachePolicy.ALL;
        receiveChunk(10L, 11L);
        assertCached(10L, 11L);
        policy = member -> member.getIdLong() != 10L;
        receiveChunk(10L, 11L, 12L);
        assertCached(11L, 12L);
    }

    @Test
    void newMemberIsNotEvictedByActiveMembersOfTheSameSecond() {
        // The only tracked member is in the active cache
        LRUMemberCachePolicy lru = MemberCachePolicy.lru(1).withActiveMemberCache(1);
        policy = lru;
        receiveChunk(10L);
        receiveChunk(10L);
        receiveChunk(11L);
        assertCached(11L);
        receiveChunk(12L);
        assertCached(12L);
    }

    @Test
    void ownerIsUpdatedByTheChunk() {
        policy = MemberCachePolicy.ALL;
        guild.setOwnerId(10L);
        receiveChunk(10L, 11L);
        Member owner = guild.getOwner();
        assertThat(owner).isNotNull();
        assertThat(List.of(owner.getIdLong())).containsExactly(10L);
    }
}
