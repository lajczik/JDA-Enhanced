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

import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.entities.EntityBuilder;
import net.dv8tion.jda.internal.entities.GuildImpl;
import net.dv8tion.jda.internal.entities.MemberImpl;
import net.dv8tion.jda.internal.entities.SelfUserImpl;
import net.dv8tion.jda.internal.entities.UserImpl;
import net.dv8tion.jda.internal.utils.cache.SnowflakeCacheViewImpl;
import net.dv8tion.jda.test.IntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

public class CompactEntityTest extends IntegrationTest {
    private static final long USER_ID = 86699011792191488L;

    @BeforeEach
    void setupCacheFlags() {
        when(jda.getCacheFlags()).thenReturn(EnumSet.noneOf(CacheFlag.class));
        when(jda.getSelfUser()).thenReturn(new SelfUserImpl(1L, jda));
        when(jda.getUsersView()).thenReturn(new SnowflakeCacheViewImpl<>(User.class, User::getName));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(
            strings = {
                "0123456789abcdef0123456789abcdef",
                "a_ffffffffffffffff8000000000000000",
                "a_00000000000000000000000000000000",
                "00000000000000000000000000000000",
                "0123456789ABCDEF0123456789abcdef",
                "a_0123456789abcdef",
                "a_0123456789abcdef0123456789abcdeg",
                "clyde",
                ""
            })
    void avatarIdIsRestoredExactly(String avatarId) {
        UserImpl user = new UserImpl(USER_ID, jda);
        user.setAvatarId("a_11111111111111112222222222222222");
        user.setAvatarId(avatarId);

        assertThat(user.getAvatarId()).isEqualTo(avatarId);
        assertThat(user.hasAvatarId(avatarId)).isTrue();
        assertThat(user.hasAvatarId("a_11111111111111112222222222222222")).isFalse();
        assertThat(user.hasAvatarId("33333333333333334444444444444444")).isFalse();
        assertThat(user.hasAvatarId("other")).isFalse();
        assertThat(user.hasAvatarId(null)).isEqualTo(avatarId == null);
    }

    @Test
    void rawAvatarIdDoesNotReplaceOtherExtras() {
        UserImpl user = new UserImpl(USER_ID, jda);
        user.setAvatarId("raw");
        PrivateChannel channel = mock(PrivateChannel.class);
        when(channel.getIdLong()).thenReturn(5L);
        user.setPrivateChannel(channel);
        assertThat(user.getAvatarId()).isEqualTo("raw");
        user.setAvatarId("0123456789abcdef0123456789abcdef");
        assertThat(user.getAvatarId()).isEqualTo("0123456789abcdef0123456789abcdef");
        user.setPrivateChannel(null);
        assertThat(user.getAvatarId()).isEqualTo("0123456789abcdef0123456789abcdef");
    }

    private MemberImpl createMember() {
        GuildImpl guild = new GuildImpl(jda, 125227483518861312L);
        return new MemberImpl(guild, new UserImpl(USER_ID, jda));
    }

    @Test
    void packedMemberFieldsAreIndependent() {
        MemberImpl member = createMember();
        long joined = Instant.parse("2099-12-31T23:59:59.999Z").toEpochMilli();
        assertThat(member.hasTimeJoined()).isFalse();
        assertThat(member.isPending()).isFalse();
        assertThat(member.getFlagsRaw()).isZero();

        member.setPending(true);
        member.setJoinDate(joined);
        for (int flags : new int[] {0, 1, (1 << 21) - 1, 1 << 21, 0x7fffffff, 5}) {
            member.setFlags(flags);
            member.setNickname(flags == 5 ? null : "nick");
            assertThat(member.getFlagsRaw()).isEqualTo(flags);
            assertThat(member.isPending()).isTrue();
            assertThat(member.getTimeJoined().toInstant().toEpochMilli()).isEqualTo(joined);
        }

        member.setPending(false);
        assertThat(member.getFlagsRaw()).isEqualTo(5);
        assertThat(member.hasTimeJoined()).isTrue();
        member.setJoinDate(0L);
        assertThat(member.hasTimeJoined()).isFalse();
        assertThat(member.getFlagsRaw()).isEqualTo(5);
    }

    @Test
    void rolesSurviveChangesToExtras() {
        MemberImpl member = createMember();
        Role role = mock(Role.class);
        when(role.getIdLong()).thenReturn(1L);
        member.setRoles(new Role[] {role});
        assertThat(member.getUnsortedRoles()).containsExactly(role);

        member.setNickname("nick");
        member.setBoostDate(1000L);
        assertThat(member.getUnsortedRoles()).containsExactly(role);

        member.removeRole(1L);
        assertThat(member.getUnsortedRoles()).isEmpty();
        assertThat(member.getNickname()).isEqualTo("nick");

        member.setRoles(new Role[] {role});
        member.setNickname(null);
        member.setBoostDate(0L);
        assertThat(member.getUnsortedRoles()).containsExactly(role);
        assertThat(member.isBoosting()).isFalse();
    }

    @Test
    void expiredTimeoutIsNotStored() {
        assertThat(createWithTimeout(OffsetDateTime.now(ZoneOffset.UTC).minusDays(1))
                        .getTimeOutEnd())
                .isNull();
        Member active = createWithTimeout(OffsetDateTime.now(ZoneOffset.UTC).plusDays(1));
        assertThat(active.getTimeOutEnd()).isNotNull();
        assertThat(active.isTimedOut()).isTrue();
    }

    private Member createWithTimeout(OffsetDateTime end) {
        GuildImpl guild = new GuildImpl(jda, 125227483518861312L);
        DataObject json = DataObject.empty()
                .put("user", DataObject.empty().put("id", USER_ID).put("username", "test"))
                .put("roles", DataArray.empty())
                .put("joined_at", "2024-01-01T00:00:00.000000+00:00")
                .put("communication_disabled_until", end.toString());
        return new EntityBuilder(jda).createMember(guild, json);
    }
}
