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
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.Channel;
import net.dv8tion.jda.api.managers.AudioManager;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import net.dv8tion.jda.api.utils.cache.CacheView;
import net.dv8tion.jda.internal.entities.GuildImpl;
import net.dv8tion.jda.internal.entities.MemberImpl;
import net.dv8tion.jda.internal.entities.RoleImpl;
import net.dv8tion.jda.internal.entities.SelfUserImpl;
import net.dv8tion.jda.internal.entities.UserImpl;
import net.dv8tion.jda.internal.entities.channel.concrete.TextChannelImpl;
import net.dv8tion.jda.internal.handle.EventCache;
import net.dv8tion.jda.internal.requests.WebSocketClient;
import net.dv8tion.jda.internal.utils.Helpers;
import net.dv8tion.jda.internal.utils.UnlockHook;
import net.dv8tion.jda.internal.utils.cache.ChannelCacheViewImpl;
import net.dv8tion.jda.internal.utils.cache.SnowflakeCacheViewImpl;
import net.dv8tion.jda.test.IntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

public class GuildReferenceTest extends IntegrationTest {
    private static final long GUILD_ID = 125227483518861312L;

    private final SnowflakeCacheViewImpl<Guild> guilds = new SnowflakeCacheViewImpl<>(Guild.class, Guild::getName);
    private final SnowflakeCacheViewImpl<User> users = new SnowflakeCacheViewImpl<>(User.class, User::getName);
    private final CacheView.SimpleCacheView<AudioManager> audioManagers =
            new CacheView.SimpleCacheView<>(AudioManager.class, null);
    private final ChannelCacheViewImpl<Channel> channels = new ChannelCacheViewImpl<>(Channel.class);

    @BeforeEach
    void setupCaches() {
        when(jda.getCacheFlags()).thenReturn(EnumSet.noneOf(CacheFlag.class));
        when(jda.getSelfUser()).thenReturn(new SelfUserImpl(1L, jda));
        when(jda.getUsersView()).thenReturn(users);
        when(jda.getGuildsView()).thenReturn(guilds);
        when(jda.getChannelsView()).thenReturn(channels);
        when(jda.getAudioManagersView()).thenReturn(audioManagers);
        when(jda.getClient()).thenReturn(mock(WebSocketClient.class));
        when(jda.getEventCache()).thenReturn(new EventCache());
        when(jda.getGuildById(anyLong())).thenAnswer(call -> guilds.get(call.getArgument(0, Long.class)));
    }

    private GuildImpl addGuild(long id) {
        GuildImpl guild = new GuildImpl(jda, id);
        try (UnlockHook hook = guilds.writeLock()) {
            guilds.getMap().put(id, guild);
        }
        return guild;
    }

    private MemberImpl addMember(GuildImpl guild, long userId) {
        User user = users.get(userId);
        if (user == null) {
            user = new UserImpl(userId, jda);
            try (UnlockHook hook = users.writeLock()) {
                users.getMap().put(userId, user);
            }
        }
        MemberImpl member = new MemberImpl(guild, user);
        try (UnlockHook hook = guild.getMembersView().writeLock()) {
            guild.getMembersView().getMap().put(userId, member);
        }
        return member;
    }

    @Test
    void entitiesSwitchToTheNewGuildAfterRejoin() {
        GuildImpl oldGuild = addGuild(GUILD_ID);
        MemberImpl member = addMember(oldGuild, 10L);
        RoleImpl role = new RoleImpl(20L, oldGuild);
        TextChannelImpl channel = new TextChannelImpl(30L, oldGuild);

        clearInvocations(jda);
        assertThat(member.getGuild()).isSameAs(oldGuild);
        assertThat(role.getGuild()).isSameAs(oldGuild);
        assertThat(channel.getGuild()).isSameAs(oldGuild);
        verify(jda, never()).getGuildById(anyLong());

        // Entities still work after the guild was removed
        oldGuild.invalidate();
        assertThat(guilds.get(GUILD_ID)).isNull();
        assertThat(member.getGuild()).isSameAs(oldGuild);
        assertThat(role.getGuild()).isSameAs(oldGuild);
        assertThat(channel.getGuild()).isSameAs(oldGuild);

        GuildImpl newGuild = addGuild(GUILD_ID);
        assertThat(member.getGuild()).isSameAs(newGuild);
        assertThat(role.getGuild()).isSameAs(newGuild);
        assertThat(channel.getGuild()).isSameAs(newGuild);
    }

    @Test
    void invalidateOnlyRemovesUsersWithoutMutualGuild() {
        GuildImpl guild = addGuild(GUILD_ID);
        GuildImpl small = addGuild(2L);
        GuildImpl large = addGuild(3L);
        for (long id = 1; id <= 20; id++) {
            addMember(guild, id);
        }
        addMember(small, 5L);
        for (long id = 15; id < 100; id++) {
            addMember(large, id);
        }

        guild.invalidate();

        assertThat(users.get(1L)).as("Self user").isNotNull();
        assertThat(users.get(5L)).isNotNull();
        for (long id = 2; id < 15; id++) {
            if (id != 5L) {
                assertThat(users.get(id)).isNull();
            }
        }
        for (long id = 15; id < 100; id++) {
            assertThat(users.get(id)).isNotNull();
        }
    }

    @Test
    void areMembersRequiresAllUsers() {
        GuildImpl guild = addGuild(GUILD_ID);
        Member first = addMember(guild, 10L);
        Member second = addMember(guild, 11L);
        User stranger = new UserImpl(12L, jda);

        assertThat(Helpers.areMembers(guild, new Member[0])).isTrue();
        assertThat(Helpers.areMembers(guild, new Member[] {first, second})).isTrue();
        assertThat(Helpers.areMembers(guild, new User[] {first.getUser(), stranger}))
                .isFalse();
    }

    @Test
    void roleArraysAreStillSharedAfterTheGuildGrows() {
        GuildImpl guild = addGuild(GUILD_ID);
        Role[] roles = {new RoleImpl(1L, guild), new RoleImpl(2L, guild)};
        for (long id = 1; id <= 100; id++) {
            addMember(guild, id);
        }
        Role[] shared = guild.internRoles(roles.clone());
        assertThat(guild.internRoles(roles.clone())).isSameAs(shared);

        for (long id = 101; id <= 600; id++) {
            addMember(guild, id);
        }
        assertThat(guild.internRoles(roles.clone())).isSameAs(shared);
        assertThat(guild.internRoles(new Role[] {roles[1], roles[0]})).isNotSameAs(shared);
    }
}
