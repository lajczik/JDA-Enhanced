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

package net.dv8tion.jda.test.util;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.dv8tion.jda.api.OnlineStatus;
import net.dv8tion.jda.api.entities.ClientType;
import net.dv8tion.jda.api.entities.ISnowflake;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.RoleColors;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.audio.AudioEncryption;
import net.dv8tion.jda.internal.audio.AudioPacket;
import net.dv8tion.jda.internal.audio.CryptoAdapter;
import net.dv8tion.jda.internal.entities.EntityBuilder;
import net.dv8tion.jda.internal.entities.GuildImpl;
import net.dv8tion.jda.internal.entities.GuildVoiceStateImpl;
import net.dv8tion.jda.internal.entities.MemberImpl;
import net.dv8tion.jda.internal.entities.MemberPresenceImpl;
import net.dv8tion.jda.internal.entities.RoleImpl;
import net.dv8tion.jda.internal.entities.channel.concrete.ThreadChannelImpl;
import net.dv8tion.jda.internal.entities.emoji.RichCustomEmojiImpl;
import net.dv8tion.jda.internal.utils.ResizingByteBuf;
import net.dv8tion.jda.internal.utils.UnlockHook;
import net.dv8tion.jda.internal.utils.cache.PrimaryGuildInterner;
import net.dv8tion.jda.internal.utils.cache.SnowflakeCacheViewImpl;
import net.dv8tion.jda.internal.utils.requestbody.JsonRequestBody;
import net.dv8tion.jda.test.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EntityAndAudioOptimizationTest {
    private static GuildImpl mockGuild(JDAImpl jda) {
        GuildImpl guild = mock(GuildImpl.class);
        when(guild.getJDA()).thenReturn(jda);
        when(jda.getCacheFlags()).thenReturn(EnumSet.noneOf(CacheFlag.class));
        return guild;
    }

    @Test
    void memberPresenceBitPackingPreservesStatusesAndActiveClients() {
        MemberPresenceImpl presence = new MemberPresenceImpl();
        assertThat(presence.getOnlineStatus()).isEqualTo(OnlineStatus.OFFLINE);
        assertThat(presence.getActiveClients()).isEmpty();
        assertThat(presence.getClientStatus()).isEmpty();
        assertThat(presence.getOnlineStatus(ClientType.DESKTOP)).isEqualTo(OnlineStatus.OFFLINE);

        for (OnlineStatus status : OnlineStatus.values()) {
            presence.setOnlineStatus(status);
            assertThat(presence.getOnlineStatus()).isEqualTo(status);
        }

        presence.setOnlineStatus(OnlineStatus.DO_NOT_DISTURB);
        presence.setOnlineStatus(ClientType.DESKTOP, OnlineStatus.ONLINE);
        presence.setOnlineStatus(ClientType.MOBILE, OnlineStatus.IDLE);
        presence.setOnlineStatus(ClientType.WEB, OnlineStatus.DO_NOT_DISTURB);
        presence.setOnlineStatus(ClientType.UNKNOWN, OnlineStatus.INVISIBLE);

        assertThat(presence.getOnlineStatus()).isEqualTo(OnlineStatus.DO_NOT_DISTURB);
        assertThat(presence.getOnlineStatus(ClientType.DESKTOP)).isEqualTo(OnlineStatus.ONLINE);
        assertThat(presence.getOnlineStatus(ClientType.MOBILE)).isEqualTo(OnlineStatus.IDLE);
        assertThat(presence.getOnlineStatus(ClientType.WEB)).isEqualTo(OnlineStatus.DO_NOT_DISTURB);
        assertThat(presence.getOnlineStatus(ClientType.UNKNOWN)).isEqualTo(OnlineStatus.INVISIBLE);
        assertThat(presence.getActiveClients())
                .containsExactlyInAnyOrder(ClientType.DESKTOP, ClientType.MOBILE, ClientType.WEB, ClientType.UNKNOWN);
        assertThat(presence.getClientStatus())
                .containsEntry(ClientType.DESKTOP, OnlineStatus.ONLINE)
                .containsEntry(ClientType.MOBILE, OnlineStatus.IDLE)
                .containsEntry(ClientType.WEB, OnlineStatus.DO_NOT_DISTURB)
                .containsEntry(ClientType.UNKNOWN, OnlineStatus.INVISIBLE);

        presence.setOnlineStatus(ClientType.MOBILE, OnlineStatus.OFFLINE);
        assertThat(presence.getOnlineStatus(ClientType.MOBILE)).isEqualTo(OnlineStatus.OFFLINE);
        assertThat(presence.getActiveClients()).doesNotContain(ClientType.MOBILE);
        assertThat(presence.getClientStatus()).doesNotContainKey(ClientType.MOBILE);

        presence.setOnlineStatus(ClientType.DESKTOP, OnlineStatus.UNKNOWN);
        assertThat(presence.getOnlineStatus(ClientType.DESKTOP)).isEqualTo(OnlineStatus.UNKNOWN);
        assertThat(presence.getActiveClients()).contains(ClientType.DESKTOP);
    }

    @Test
    void memberPendingBitDoesNotCollideWithFlagsRaw() {
        JDAImpl jda = mock(JDAImpl.class);
        GuildImpl guild = mockGuild(jda);
        User user = mock(User.class);
        when(user.getJDA()).thenReturn(jda);

        MemberImpl member = new MemberImpl(guild, user);
        assertThat(member.getJDA()).isSameAs(jda);
        assertThat(member.isPending()).isFalse();
        assertThat(member.getFlagsRaw()).isZero();

        member.setPending(true);
        assertThat(member.isPending()).isTrue();
        assertThat(member.getFlagsRaw()).isZero();

        int sampleFlags = 1 | (1 << 2) | (1 << 9);
        member.setFlags(sampleFlags);
        assertThat(member.isPending()).isTrue();
        assertThat(member.getFlagsRaw()).isEqualTo(sampleFlags);

        member.setPending(false);
        assertThat(member.isPending()).isFalse();
        assertThat(member.getFlagsRaw()).isEqualTo(sampleFlags);

        member.setFlags(1 << 3);
        assertThat(member.isPending()).isFalse();
        assertThat(member.getFlagsRaw()).isEqualTo(1 << 3);
    }

    @Test
    void guildVoiceStateBooleanFlagsStayIndependent() {
        JDAImpl jda = mock(JDAImpl.class);
        GuildImpl guild = mockGuild(jda);
        User user = mock(User.class);
        when(user.getJDA()).thenReturn(jda);
        MemberImpl member = new MemberImpl(guild, user);

        GuildVoiceStateImpl vs = new GuildVoiceStateImpl(member);
        assertThat(vs.getJDA()).isSameAs(jda);
        assertThat(vs.isGuildMuted()).isFalse();
        assertThat(vs.isGuildDeafened()).isFalse();
        assertThat(vs.isSelfMuted()).isFalse();
        assertThat(vs.isSelfDeafened()).isFalse();
        assertThat(vs.isSuppressed()).isFalse();
        assertThat(vs.isStream()).isFalse();
        assertThat(vs.isSendingVideo()).isFalse();

        vs.setGuildMuted(true);
        vs.setSelfDeafened(true);
        vs.setSuppressed(true);
        vs.setVideo(true);

        assertThat(vs.isGuildMuted()).isTrue();
        assertThat(vs.isMuted()).isTrue();
        assertThat(vs.isGuildDeafened()).isFalse();
        assertThat(vs.isSelfMuted()).isFalse();
        assertThat(vs.isSelfDeafened()).isTrue();
        assertThat(vs.isDeafened()).isTrue();
        assertThat(vs.isSuppressed()).isTrue();
        assertThat(vs.isStream()).isFalse();
        assertThat(vs.isSendingVideo()).isTrue();

        vs.setGuildMuted(false);
        vs.setStream(true);
        assertThat(vs.isGuildMuted()).isFalse();
        assertThat(vs.isMuted()).isFalse();
        assertThat(vs.isStream()).isTrue();
        assertThat(vs.isSendingVideo()).isTrue();
    }

    @Test
    void richCustomEmojiLazyRolesAndBitFlags() {
        JDAImpl jda = mock(JDAImpl.class);
        GuildImpl guild = mockGuild(jda);
        Role roleA = mock(Role.class);
        Role roleB = mock(Role.class);

        RichCustomEmojiImpl emoji = new RichCustomEmojiImpl(12345L, guild);
        assertThat(emoji.getJDA()).isSameAs(jda);
        assertThat(emoji.hasRoles()).isFalse();
        assertThat(emoji.getRoles()).isEmpty();

        emoji.setName("wave").setManaged(true).setAvailable(false).setAnimated(true);
        assertThat(emoji.isManaged()).isTrue();
        assertThat(emoji.isAvailable()).isFalse();
        assertThat(emoji.isAnimated()).isTrue();

        RichCustomEmojiImpl emptyCopy = emoji.copy();
        assertThat(emptyCopy.getRoles()).isEmpty();
        assertThat(emptyCopy.isManaged()).isTrue();
        assertThat(emptyCopy.isAvailable()).isFalse();
        assertThat(emptyCopy.isAnimated()).isTrue();

        emoji.getRoleSet().add(roleA);
        emoji.getRoleSet().add(roleB);
        assertThat(emoji.hasRoles()).isTrue();
        assertThat(emoji.getRoles()).containsExactlyInAnyOrder(roleA, roleB);

        emoji.removeRole(roleA);
        assertThat(emoji.hasRoles()).isTrue();
        assertThat(emoji.getRoles()).containsExactly(roleB);

        emoji.removeRole(roleB);
        assertThat(emoji.hasRoles()).isFalse();
        assertThat(emoji.getRoles()).isEmpty();

        emoji.getRoleSet().add(roleA);
        RichCustomEmojiImpl populatedCopy = emoji.copy();
        assertThat(populatedCopy.getRoles()).containsExactly(roleA);

        emoji.clearRoles();
        assertThat(emoji.hasRoles()).isFalse();
        assertThat(emoji.getRoles()).isEmpty();
        assertThat(populatedCopy.getRoles()).containsExactly(roleA);
    }

    @EnumSource
    @ParameterizedTest
    void directPooledByteBufZeroCopyAudioRoundtrip(AudioEncryption encryption) {
        byte[] key = new byte[32];
        ThreadLocalRandom.current().nextBytes(key);
        CryptoAdapter adapter = CryptoAdapter.getAdapter(encryption, key);

        ByteBuffer rawPacket = ByteBuffer.allocate(12 + 4);
        rawPacket.put(AudioPacket.RTP_VERSION_PAD_EXTEND);
        rawPacket.put(AudioPacket.RTP_PAYLOAD_TYPE);
        rawPacket.putChar((char) 77);
        rawPacket.putInt(9001);
        rawPacket.putInt(4242);
        rawPacket.put("opus".getBytes(StandardCharsets.UTF_8));
        AudioPacket original = new AudioPacket(rawPacket.array());

        try (ResizingByteBuf encBuf = new ResizingByteBuf(512);
                ResizingByteBuf decBuf = new ResizingByteBuf(512)) {
            original.asEncryptedPacket(adapter, encBuf);
            int len = encBuf.buffer().readableBytes();

            // 1) readerIndex == 0 direct pooled ByteBuf (triggers zero-copy AudioPacket.decryptPacket fast path)
            ByteBuf direct = PooledByteBufAllocator.DEFAULT.directBuffer(len);
            try {
                direct.writeBytes(encBuf.buffer(), 0, len);
                ByteBuffer decryptedPayload =
                        AudioPacket.decryptPacket(direct, adapter, Constants.MINN_USER_ID, decBuf);
                assertThat(decryptedPayload).isNotNull();
                assertThat(direct.readerIndex()).isZero();
                byte[] out = new byte[4];
                decryptedPayload.get(out);
                assertThat(new String(out, StandardCharsets.UTF_8)).isEqualTo("opus");
                assertThat(AudioPacket.readSequence(direct)).isEqualTo((char) 77);
                assertThat(AudioPacket.readTimestamp(direct)).isEqualTo(9001);
                assertThat(AudioPacket.readSSRC(direct)).isEqualTo(4242);
            } finally {
                direct.release();
            }

            // 2) non-zero readerIndex direct pooled ByteBuf (verifies safe fallback path)
            ByteBuf offsetDirect = PooledByteBufAllocator.DEFAULT.directBuffer(len + 8);
            try {
                offsetDirect.writeLong(0x1122334455667788L);
                offsetDirect.readLong();
                offsetDirect.writeBytes(encBuf.buffer(), 0, len);
                ByteBuffer decryptedPayload =
                        AudioPacket.decryptPacket(offsetDirect, adapter, Constants.MINN_USER_ID, decBuf);
                assertThat(decryptedPayload).isNotNull();
                assertThat(offsetDirect.readerIndex()).isEqualTo(8);
                byte[] out = new byte[4];
                decryptedPayload.get(out);
                assertThat(new String(out, StandardCharsets.UTF_8)).isEqualTo("opus");
            } finally {
                offsetDirect.release();
            }
        } finally {
            adapter.release();
        }
    }

    @Test
    void memberRolesCowSortedAndRemovalPreservesOrder() {
        JDAImpl jda = mock(JDAImpl.class);
        GuildImpl guild = mockGuild(jda);
        User user = mock(User.class);
        when(user.getJDA()).thenReturn(jda);

        Role lowRole = mock(Role.class);
        Role highRole = mock(Role.class);
        when(lowRole.getIdLong()).thenReturn(10L);
        when(highRole.getIdLong()).thenReturn(20L);
        when(lowRole.compareTo(highRole)).thenReturn(-1);
        when(highRole.compareTo(lowRole)).thenReturn(1);
        when(lowRole.getColorRaw()).thenReturn(Role.DEFAULT_COLOR_RAW);
        when(highRole.getColorRaw()).thenReturn(0xFF00AA);
        RoleColors expectedColors = mock(RoleColors.class);
        when(highRole.getColors()).thenReturn(expectedColors);

        MemberImpl member = new MemberImpl(guild, user);
        assertThat(member.getRoles()).isEmpty();
        assertThat(member.getUnsortedRoles()).isEmpty();
        assertThat(member.getColors()).isEqualTo(RoleColors.DEFAULT);

        member.setRoles(new Role[] {lowRole, highRole});
        assertThat(member.getRoles()).containsExactly(highRole, lowRole);
        assertThat(member.getUnsortedRoles()).containsExactly(highRole, lowRole);
        assertThat(member.hasRole(10L)).isTrue();
        assertThat(member.hasRole(999L)).isFalse();
        assertThat(member.getRole(20L)).isSameAs(highRole);
        assertThat(member.hasAnyRole(999L, 10L)).isTrue();
        assertThat(member.hasAllRoles(10L, 20L)).isTrue();
        assertThat(member.hasAllRoles(List.of(lowRole, highRole))).isTrue();
        assertThat(member.getColors()).isSameAs(expectedColors);

        assertThat(member.removeRole(999L)).isFalse();
        assertThat(member.removeRole(20L)).isTrue();
        assertThat(member.getRoles()).containsExactly(lowRole);
        assertThat(member.getColors()).isEqualTo(RoleColors.DEFAULT);
        assertThat(member.removeRole(10L)).isTrue();
        assertThat(member.getRoles()).isEmpty();
        assertThat(member.getRolesArray()).isEmpty();
    }

    @Test
    void primaryGuildDeduplicatesIdenticalEntries() {
        PrimaryGuildInterner.clear();
        try {
            JDAImpl jda = mock(JDAImpl.class);
            EntityBuilder builder = new EntityBuilder(jda);
            DataObject json1 = DataObject.empty()
                    .put("identity_guild_id", 123456789012345678L)
                    .put("identity_enabled", true)
                    .put("tag", "GIT")
                    .put("badge", "ec60c5e6d1f14d3bbff586e2e0b9e54e");
            DataObject json2 = DataObject.empty()
                    .put("identity_guild_id", 123456789012345678L)
                    .put("identity_enabled", true)
                    .put("tag", new String("GIT"))
                    .put("badge", new String("ec60c5e6d1f14d3bbff586e2e0b9e54e"));
            DataObject jsonDisabled = DataObject.empty()
                    .put("identity_guild_id", 123456789012345678L)
                    .put("identity_enabled", false)
                    .put("tag", "GIT")
                    .put("badge", "ec60c5e6d1f14d3bbff586e2e0b9e54e");
            DataObject jsonDiff = DataObject.empty()
                    .put("identity_guild_id", 123456789012345678L)
                    .put("identity_enabled", true)
                    .put("tag", "MEOW")
                    .put("badge", "62be84b4bf0180bfcaf2d95c6e11b556");

            User.PrimaryGuild pg1 = builder.createPrimaryGuild(json1);
            User.PrimaryGuild pg2 = builder.createPrimaryGuild(json2);
            User.PrimaryGuild pgDisabled = builder.createPrimaryGuild(jsonDisabled);
            assertThat(pg1).isNotNull().isSameAs(pg2);
            assertThat(pgDisabled).isNotNull().isNotSameAs(pg1);

            // Existing fast-path returns the same instance even when tag changed in cache
            assertThat(builder.createPrimaryGuild(json2, pg1)).isSameAs(pg1);

            // Evict pg1 from L1 by flooding 3000 distinct guild IDs, then verify L2 weak interner still returns pg1!
            for (int i = 0; i < 3000; i++) {
                PrimaryGuildInterner.intern(9_000_000_000_000L + i, true, "T" + i, "b" + i);
            }
            User.PrimaryGuild pgFromL2 = builder.createPrimaryGuild(json2);
            assertThat(pgFromL2).isSameAs(pg1);

            // Updated tag/badge on same guildId yields new canonical instance
            User.PrimaryGuild pgDiff = builder.createPrimaryGuild(jsonDiff);
            assertThat(pgDiff).isNotNull().isNotSameAs(pg1);
        } finally {
            PrimaryGuildInterner.clear();
        }
    }

    @Test
    void memberRolesResortAutomaticallyAfterGuildRolePositionUpdate() {
        JDAImpl jda = mock(JDAImpl.class);
        when(jda.getCacheFlags()).thenReturn(EnumSet.noneOf(CacheFlag.class));
        GuildImpl guild = new GuildImpl(jda, 100L);
        User user = mock(User.class);
        when(user.getJDA()).thenReturn(jda);

        RoleImpl roleA = new RoleImpl(10L, guild).setRawPosition(1).setPrimaryColor(0xFF0000);
        RoleImpl roleB = new RoleImpl(20L, guild).setRawPosition(5).setPrimaryColor(0x0000FF);

        MemberImpl member = new MemberImpl(guild, user);
        member.setRoles(new Role[] {roleA, roleB});

        assertThat(member.getRoles()).containsExactly(roleB, roleA);
        assertThat(member.getColors().getPrimaryRaw()).isEqualTo(0x0000FF);

        // Moving roleA above roleB must invalidate cached sort order lazily
        roleA.setRawPosition(10);
        assertThat(member.getRoles()).containsExactly(roleA, roleB);
        assertThat(member.getColors().getPrimaryRaw()).isEqualTo(0xFF0000);
    }

    @Test
    void memberExtrasImmutableRoleListAndRoleArrayInterning() {
        JDAImpl jda = mock(JDAImpl.class);
        when(jda.getCacheFlags()).thenReturn(EnumSet.noneOf(CacheFlag.class));
        GuildImpl guild = new GuildImpl(jda, 200L);
        RoleImpl r1 = new RoleImpl(1L, guild).setRawPosition(1);
        RoleImpl r2 = new RoleImpl(2L, guild).setRawPosition(5);
        RoleImpl r3 = new RoleImpl(3L, guild).setRawPosition(2);

        // Populate >= 32 members to activate per-guild role[] interning
        try (var hook = guild.getMembersView().writeLock()) {
            for (int i = 0; i < 32; i++) {
                User u = new net.dv8tion.jda.internal.entities.UserImpl(1000L + i, jda).setName("u" + i);
                MemberImpl m = new MemberImpl(guild, u);
                guild.getMembersView().getMap().put(u.getIdLong(), m);
            }
        }

        MemberImpl m1 = new MemberImpl(guild, new net.dv8tion.jda.internal.entities.UserImpl(1L, jda).setName("a"));
        MemberImpl m2 = new MemberImpl(guild, new net.dv8tion.jda.internal.entities.UserImpl(2L, jda).setName("b"));
        m1.setRoles(new Role[] {r1, r2});
        m2.setRoles(new Role[] {r2, r1});

        assertThat(m1.getRolesArray()).isSameAs(m2.getRolesArray());
        assertThat(m1.getRoles()).containsExactly(r2, r1);
        assertThat(m1.getRoles().contains(r1)).isTrue();
        assertThat(m1.getRoles().contains(r3)).isFalse();
        assertThat(m1.getRoles().indexOf(r1)).isEqualTo(1);
        assertThat(m1.getRoles().toArray()).containsExactly(r2, r1);

        // Sparse MemberExtras defaults, mutations, and collapse back to null
        assertThat(m1.getNickname()).isNull();
        assertThat(m1.getAvatarId()).isNull();
        assertThat(m1.getBannerId()).isNull();
        assertThat(m1.getBoostDateRaw()).isZero();
        assertThat(m1.getTimeOutEndRaw()).isZero();

        m1.setNickname("nick")
                .setAvatarId("av")
                .setBannerId("bn")
                .setBoostDate(1234L)
                .setTimeOutEnd(5678L);
        assertThat(m1.getNickname()).isEqualTo("nick");
        assertThat(m1.getAvatarId()).isEqualTo("av");
        assertThat(m1.getBannerId()).isEqualTo("bn");
        assertThat(m1.getBoostDateRaw()).isEqualTo(1234L);
        assertThat(m1.getTimeOutEndRaw()).isEqualTo(5678L);

        m1.setNickname(null)
                .setAvatarId(null)
                .setBannerId(null)
                .setBoostDate(0L)
                .setTimeOutEnd(0L);
        assertThat(m1.getNickname()).isNull();
        assertThat(m1.getBoostDateRaw()).isZero();
        assertThat(m1.getTimeOutEndRaw()).isZero();

        // Cache invalidates cleanly on role position bump and manual invalidation
        Role[] beforeBump = m1.getRolesArray();
        r1.setRawPosition(20);
        MemberImpl m3 = new MemberImpl(guild, new net.dv8tion.jda.internal.entities.UserImpl(3L, jda).setName("c"));
        m3.setRoles(new Role[] {r1, r2});
        assertThat(m3.getRolesArray()).isNotSameAs(beforeBump);
        assertThat(m1.getRoles()).containsExactly(r1, r2);
    }

    @Test
    void userImplCompactBitflagsExtrasAndNameSharing() {
        JDAImpl jda = mock(JDAImpl.class);
        net.dv8tion.jda.internal.entities.UserImpl user = new net.dv8tion.jda.internal.entities.UserImpl(42L, jda);

        byte[] nameBytes = "lajczi".getBytes(StandardCharsets.UTF_8);
        String username = new String(nameBytes, StandardCharsets.UTF_8);
        String matchingGlobal = new String(nameBytes, StandardCharsets.UTF_8);
        assertThat(matchingGlobal).isNotSameAs(username);
        user.setName(username).setGlobalName(matchingGlobal);
        assertThat(user.getGlobalName()).isSameAs(username);

        // Bitpacked bot/system isolation with public flags
        user.setBot(true).setSystem(true).setFlags(User.UserFlag.ACTIVE_DEVELOPER.getRawValue());
        assertThat(user.isBot()).isTrue();
        assertThat(user.isSystem()).isTrue();
        assertThat(user.getFlagsRaw()).isEqualTo(User.UserFlag.ACTIVE_DEVELOPER.getRawValue());
        assertThat(user.getFlags()).containsExactly(User.UserFlag.ACTIVE_DEVELOPER);

        user.setFlags(User.UserFlag.HYPESQUAD_BALANCE.getRawValue());
        assertThat(user.isBot()).isTrue();
        assertThat(user.isSystem()).isTrue();
        assertThat(user.getFlagsRaw()).isEqualTo(User.UserFlag.HYPESQUAD_BALANCE.getRawValue());

        user.setBot(false).setSystem(false);
        assertThat(user.isBot()).isFalse();
        assertThat(user.isSystem()).isFalse();
        assertThat(user.getFlagsRaw()).isEqualTo(User.UserFlag.HYPESQUAD_BALANCE.getRawValue());

        // Polymorphic extra state machine: null -> PrimaryGuild -> +Profile -> -Profile
        try {
            User.PrimaryGuild pg = PrimaryGuildInterner.intern(999L, true, "TAG", "badge");
            user.setPrimaryGuild(pg);
            assertThat(user.getPrimaryGuild()).isSameAs(pg);
            assertThat(user.getProfile()).isNull();

            User.Profile profile = new User.Profile(42L, "banner", 0x112233);
            user.setProfile(profile);
            assertThat(user.getPrimaryGuild()).isSameAs(pg);
            assertThat(user.getProfile()).isSameAs(profile);

            user.setProfile(null);
            assertThat(user.getPrimaryGuild()).isSameAs(pg);
            assertThat(user.getProfile()).isNull();
        } finally {
            PrimaryGuildInterner.clear();
        }
    }

    @Test
    void optimizedEnumLookupsMatchAllConstants() {
        for (net.dv8tion.jda.api.entities.MessageType mt : net.dv8tion.jda.api.entities.MessageType.values()) {
            assertThat(net.dv8tion.jda.api.entities.MessageType.fromId(mt.getId()))
                    .isSameAs(mt);
        }
        assertThat(net.dv8tion.jda.api.entities.MessageType.fromId(999))
                .isSameAs(net.dv8tion.jda.api.entities.MessageType.UNKNOWN);

        for (net.dv8tion.jda.api.entities.channel.ChannelType ct :
                net.dv8tion.jda.api.entities.channel.ChannelType.values()) {
            assertThat(net.dv8tion.jda.api.entities.channel.ChannelType.fromId(ct.getId()))
                    .isSameAs(ct);
        }
        assertThat(net.dv8tion.jda.api.entities.channel.ChannelType.fromId(999))
                .isSameAs(net.dv8tion.jda.api.entities.channel.ChannelType.UNKNOWN);

        for (OnlineStatus os : OnlineStatus.values()) {
            assertThat(OnlineStatus.fromKey(os.getKey())).isSameAs(os);
            if (!os.getKey().isEmpty()) {
                assertThat(OnlineStatus.fromKey(os.getKey().toUpperCase(java.util.Locale.ROOT)))
                        .isSameAs(os);
            }
        }
        for (ClientType ct : ClientType.values()) {
            assertThat(ClientType.fromKey(ct.getKey())).isSameAs(ct);
        }
        for (net.dv8tion.jda.api.entities.EmbedType et : net.dv8tion.jda.api.entities.EmbedType.values()) {
            assertThat(net.dv8tion.jda.api.entities.EmbedType.fromKey(
                            et == net.dv8tion.jda.api.entities.EmbedType.UNKNOWN
                                    ? ""
                                    : et.name().equals("AUTO_MODERATION")
                                            ? "auto_moderation_message"
                                            : et.name().toLowerCase(java.util.Locale.ROOT)))
                    .isSameAs(et);
        }
        assertThat(net.dv8tion.jda.api.entities.EmbedType.fromKey(null))
                .isSameAs(net.dv8tion.jda.api.entities.EmbedType.UNKNOWN);

        // Permission offset 28 is shared between MANAGE_ROLES and MANAGE_PERMISSIONS!
        assertThat(net.dv8tion.jda.api.Permission.getFromOffset(28))
                .isSameAs(net.dv8tion.jda.api.Permission.MANAGE_ROLES);
        assertThat(net.dv8tion.jda.api.Permission.getPermissions(1L << 28))
                .containsExactlyInAnyOrder(
                        net.dv8tion.jda.api.Permission.MANAGE_ROLES, net.dv8tion.jda.api.Permission.MANAGE_PERMISSIONS);
        assertThat(net.dv8tion.jda.api.Permission.getFromOffset(47)).isSameAs(net.dv8tion.jda.api.Permission.UNKNOWN);
        for (User.UserFlag flag : User.UserFlag.values()) {
            if (flag != User.UserFlag.UNKNOWN) {
                assertThat(User.UserFlag.getFromOffset(flag.getOffset())).isSameAs(flag);
                assertThat(User.UserFlag.getFlags(flag.getRawValue())).containsExactly(flag);
            }
        }
    }

    @Test
    void listenerAdapterAndAnnotatedEventManagerDispatchCorrectly() {
        JDAImpl jda = mock(JDAImpl.class);
        java.util.List<String> calls = new java.util.ArrayList<>();
        net.dv8tion.jda.api.hooks.ListenerAdapter listener = new net.dv8tion.jda.api.hooks.ListenerAdapter() {
            @Override
            public void onGenericEvent(net.dv8tion.jda.api.events.GenericEvent event) {
                calls.add("generic");
            }

            @Override
            public void onGatewayPing(net.dv8tion.jda.api.events.GatewayPingEvent event) {
                calls.add("ping");
            }
        };

        net.dv8tion.jda.api.events.GatewayPingEvent pingEvent =
                new net.dv8tion.jda.api.events.GatewayPingEvent(jda, 42L);
        listener.onEvent(pingEvent);
        listener.onEvent(
                new net.dv8tion.jda.api.events.session.ShutdownEvent(jda, java.time.OffsetDateTime.now(), 1000));
        assertThat(calls).containsExactly("generic", "ping", "generic");

        calls.clear();
        net.dv8tion.jda.api.hooks.AnnotatedEventManager manager = new net.dv8tion.jda.api.hooks.AnnotatedEventManager();
        Object annotatedListener = new Object() {
            @net.dv8tion.jda.api.hooks.SubscribeEvent
            public void onPing(net.dv8tion.jda.api.events.GatewayPingEvent event) {
                calls.add("annotated:" + event.getOldPing());
            }
        };
        manager.register(annotatedListener);
        manager.handle(pingEvent);
        manager.unregister(annotatedListener);
        manager.handle(pingEvent);
        assertThat(calls).containsExactly("annotated:42");
    }

    @Test
    void lruMemberCachePolicyTracksActiveWithoutDoubleCountAndEvictsSingle() {
        JDAImpl jda = mock(JDAImpl.class);
        GuildImpl guild = mockGuild(jda);
        List<Long> unloaded = new java.util.ArrayList<>();
        when(guild.unloadMember(org.mockito.ArgumentMatchers.anyLong())).thenAnswer(inv -> {
            unloaded.add(inv.getArgument(0));
            return true;
        });

        net.dv8tion.jda.api.utils.MemberCachePolicy policy = net.dv8tion.jda.api.utils.MemberCachePolicy.lru(10);
        MemberImpl[] members = new MemberImpl[15];
        for (int i = 0; i < 15; i++) {
            MemberImpl m = mock(MemberImpl.class);
            when(m.getIdLong()).thenReturn(1000L + i);
            when(m.getGuild()).thenReturn(guild);
            members[i] = m;
        }

        // Access members[0] multiple times -> promotes to activeMemberCache (threshold = 10% of 10 = 1, > 1 => 2nd
        // access)
        assertThat(policy.cacheMember(members[0])).isTrue();
        assertThat(policy.cacheMember(members[0])).isTrue();
        assertThat(policy.cacheMember(members[0])).isTrue();
        assertThat(policy.cacheMember(members[0])).isTrue();

        // Fill remaining 9 slots without premature eviction of active member 0
        for (int i = 1; i <= 9; i++) {
            assertThat(policy.cacheMember(members[i])).isTrue();
        }
        assertThat(unloaded).isEmpty();

        // Re-touch member 0 to refresh LRU position, then insert member 10 -> member 1 (oldest queue) should evict
        // first
        assertThat(policy.cacheMember(members[0])).isTrue();
        assertThat(policy.cacheMember(members[10])).isTrue();
        assertThat(unloaded).doesNotContain(1000L);
        assertThat(unloaded).hasSize(1);
    }

    @Test
    void threadLocalReasonEmbedLengthUserExtraAndBuilderDirectEventHandling() throws Exception {
        // ThreadLocalReason across threads without lazy race
        net.dv8tion.jda.api.audit.ThreadLocalReason.setCurrent("audit-1");
        assertThat(net.dv8tion.jda.api.audit.ThreadLocalReason.getCurrent()).isEqualTo("audit-1");
        net.dv8tion.jda.api.audit.ThreadLocalReason.resetCurrent();
        assertThat(net.dv8tion.jda.api.audit.ThreadLocalReason.getCurrent()).isNull();

        // MessageEmbed.getLength matches expected sum
        net.dv8tion.jda.api.entities.MessageEmbed embed = new net.dv8tion.jda.api.EmbedBuilder()
                .setTitle("Hello")
                .setDescription("  World  ")
                .addField("Key", "Val", false)
                .build();
        assertThat(embed.getLength()).isEqualTo(5 + 5 + 3 + 3);

        // JDABuilder.setDirectEventHandling sets explicitEventPool=true and eventPool=null
        net.dv8tion.jda.api.JDABuilder builder =
                net.dv8tion.jda.api.JDABuilder.createLight("token").setDirectEventHandling(true);
        java.lang.reflect.Field explicitField =
                net.dv8tion.jda.api.JDABuilder.class.getDeclaredField("explicitEventPool");
        explicitField.setAccessible(true);
        java.lang.reflect.Field poolField = net.dv8tion.jda.api.JDABuilder.class.getDeclaredField("eventPool");
        poolField.setAccessible(true);
        assertThat(explicitField.getBoolean(builder)).isTrue();
        assertThat(poolField.get(builder)).isNull();
        builder.setDirectEventHandling(false);
        assertThat(explicitField.getBoolean(builder)).isFalse();

        // ThreadingConfig.init must preserve explicit direct event handling (eventPool == null)
        net.dv8tion.jda.internal.utils.config.ThreadingConfig tc =
                new net.dv8tion.jda.internal.utils.config.ThreadingConfig();
        tc.setEventPool(null, false);
        tc.init(() -> "test");
        try {
            assertThat(tc.getEventPool()).isNull();
            assertThat(tc.isShutdownEventPool()).isFalse();
        } finally {
            tc.shutdownNow();
        }

        // Custom pool preserved across setDirectEventHandling(false)
        java.util.concurrent.ExecutorService customPool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            builder.setEventPool(customPool).setDirectEventHandling(false);
            assertThat(explicitField.getBoolean(builder)).isTrue();
            assertThat(poolField.get(builder)).isSameAs(customPool);
        } finally {
            customPool.shutdownNow();
        }

        // EntityBuilder.createActivity handles missing/null "type" without throwing ParsingException
        net.dv8tion.jda.api.entities.Activity noType = net.dv8tion.jda.internal.entities.EntityBuilder.createActivity(
                net.dv8tion.jda.api.utils.data.DataObject.empty().put("name", "Chess"));
        assertThat(noType.getType()).isEqualTo(net.dv8tion.jda.api.entities.Activity.ActivityType.PLAYING);
        net.dv8tion.jda.api.entities.Activity nullType = net.dv8tion.jda.internal.entities.EntityBuilder.createActivity(
                net.dv8tion.jda.api.utils.data.DataObject.empty()
                        .put("name", "Chess")
                        .putNull("type"));
        assertThat(nullType.getType()).isEqualTo(net.dv8tion.jda.api.entities.Activity.ActivityType.PLAYING);
    }

    @Test
    void lazyThreadMembersCanonicalRoleArrayAndVirtualThreadJsonBody() throws Exception {
        JDAImpl jda = mock(JDAImpl.class);
        when(jda.isCacheFlagSet(CacheFlag.ROLE_TAGS)).thenReturn(false);
        when(jda.getCacheFlags()).thenReturn(EnumSet.noneOf(CacheFlag.class));
        GuildImpl guild = new GuildImpl(jda, Constants.GUILD_ID);
        ThreadChannelImpl thread = new ThreadChannelImpl(999L, guild, ChannelType.GUILD_PUBLIC_THREAD);

        assertThat(thread.getThreadMembers()).isEmpty();
        assertThat(thread.getThreadMemberById(123L)).isNull();
        Field tmField = ThreadChannelImpl.class.getDeclaredField("threadMembers");
        tmField.setAccessible(true);
        assertThat(tmField.get(thread)).isNull();
        assertThat(thread.getThreadMemberView()).isNotNull();
        assertThat(tmField.get(thread)).isNotNull();

        RoleImpl role = new RoleImpl(777L, guild);
        Role[] singleA = role.asSingletonArray();
        Role[] singleB = guild.internRoles(new Role[] {role});
        assertThat(singleA).containsExactly(role);
        assertThat(singleB).isSameAs(singleA);

        JsonRequestBody body = new JsonRequestBody(
                DataObject.empty().put("ok", true).put("n", 42).toMap());
        AtomicReference<String> serializedRef = new AtomicReference<>();
        Thread vt = Thread.ofVirtual().start(() -> {
            ByteBuf buf = body.getByteBuf(PooledByteBufAllocator.DEFAULT);
            try {
                assertThat(buf.isDirect()).isFalse();
                serializedRef.set(buf.toString(StandardCharsets.UTF_8));
            } finally {
                buf.release();
            }
        });
        vt.join();
        assertThat(serializedRef.get()).contains("\"ok\":true").contains("\"n\":42");
    }

    @Test
    void abstractCacheViewTrimsAfterBulkRemovals() throws Exception {
        SnowflakeCacheViewImpl<ISnowflake> view =
                new SnowflakeCacheViewImpl<>(ISnowflake.class, item -> Long.toUnsignedString(item.getIdLong()));
        try (UnlockHook hook = view.writeLock()) {
            var map = view.getMap();
            for (long i = 1; i <= 400; i++) {
                long id = i;
                ISnowflake item = () -> id;
                map.put(id, item);
            }
        }

        Field elementsField = view.getClass().getSuperclass().getDeclaredField("elements");
        elementsField.setAccessible(true);
        Field keyField = Long2ObjectOpenHashMap.class.getDeclaredField("key");
        keyField.setAccessible(true);

        Long2ObjectOpenHashMap<?> rawMap = (Long2ObjectOpenHashMap<?>) elementsField.get(view);
        int peakBackingLen = ((long[]) keyField.get(rawMap)).length;
        assertThat(peakBackingLen).isGreaterThanOrEqualTo(513);

        for (long i = 1; i <= 380; i++) {
            view.remove(i);
        }
        assertThat(view.size()).isEqualTo(20);
        int trimmedBackingLen = ((long[]) keyField.get(rawMap)).length;
        assertThat(trimmedBackingLen).isLessThan(peakBackingLen);
    }
}
