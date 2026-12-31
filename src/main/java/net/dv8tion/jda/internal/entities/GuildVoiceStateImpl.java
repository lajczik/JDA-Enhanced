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

package net.dv8tion.jda.internal.entities;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.GuildVoiceState;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.concrete.StageChannel;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.Route;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.requests.CompletedRestAction;
import net.dv8tion.jda.internal.requests.RestActionImpl;
import net.dv8tion.jda.internal.utils.EntityString;
import net.dv8tion.jda.internal.utils.Helpers;

import java.time.OffsetDateTime;

import javax.annotation.Nonnull;

public class GuildVoiceStateImpl implements GuildVoiceState {
    private static final byte FLAG_SELF_MUTED = 1 << 0;
    private static final byte FLAG_SELF_DEAFENED = 1 << 1;
    private static final byte FLAG_GUILD_MUTED = 1 << 2;
    private static final byte FLAG_GUILD_DEAFENED = 1 << 3;
    private static final byte FLAG_SUPPRESSED = 1 << 4;
    private static final byte FLAG_STREAM = 1 << 5;
    private static final byte FLAG_VIDEO = 1 << 6;

    private Guild guild;
    private Member member;

    private AudioChannel connectedChannel;
    private String sessionId;
    private long requestToSpeak;
    private byte stateFlags;

    public GuildVoiceStateImpl(Member member) {
        this.guild = member.getGuild();
        this.member = member;
    }

    private GuildVoiceStateImpl setFlag(byte mask, boolean value) {
        if (value) {
            this.stateFlags |= mask;
        } else {
            this.stateFlags &= (byte) ~mask;
        }
        return this;
    }

    @Override
    public boolean isSelfMuted() {
        return (stateFlags & FLAG_SELF_MUTED) != 0;
    }

    public GuildVoiceStateImpl setSelfMuted(boolean selfMuted) {
        return setFlag(FLAG_SELF_MUTED, selfMuted);
    }

    @Override
    public boolean isSelfDeafened() {
        return (stateFlags & FLAG_SELF_DEAFENED) != 0;
    }

    public GuildVoiceStateImpl setSelfDeafened(boolean selfDeafened) {
        return setFlag(FLAG_SELF_DEAFENED, selfDeafened);
    }

    @Nonnull
    @Override
    public JDA getJDA() {
        return guild.getJDA();
    }

    @Override
    public String getSessionId() {
        return sessionId;
    }

    public GuildVoiceStateImpl setSessionId(String sessionId) {
        this.sessionId = sessionId;
        return this;
    }

    public long getRequestToSpeak() {
        return requestToSpeak;
    }

    public GuildVoiceStateImpl setRequestToSpeak(OffsetDateTime timestamp) {
        this.requestToSpeak = timestamp == null ? 0L : timestamp.toInstant().toEpochMilli();
        return this;
    }

    @Override
    public OffsetDateTime getRequestToSpeakTimestamp() {
        return requestToSpeak == 0 ? null : Helpers.toOffset(requestToSpeak);
    }

    @Nonnull
    @Override
    public RestAction<Void> approveSpeaker() {
        return update(false);
    }

    @Nonnull
    @Override
    public RestAction<Void> declineSpeaker() {
        return update(true);
    }

    private RestAction<Void> update(boolean suppress) {
        if (!(connectedChannel instanceof StageChannel) || suppress == isSuppressed()) {
            return new CompletedRestAction<>(getJDA(), null);
        }

        Member selfMember = getGuild().getSelfMember();
        boolean isSelf = selfMember.equals(member);
        if (!isSelf && !selfMember.hasPermission(connectedChannel, Permission.VOICE_MUTE_OTHERS)) {
            throw new InsufficientPermissionException(connectedChannel, Permission.VOICE_MUTE_OTHERS);
        }

        Route.CompiledRoute route = Route.Guilds.UPDATE_VOICE_STATE.compile(guild.getId(), isSelf ? "@me" : getId());
        DataObject body =
                DataObject.empty().put("channel_id", connectedChannel.getId()).put("suppress", suppress);
        return new RestActionImpl<>(getJDA(), route, body);
    }

    @Nonnull
    @Override
    public RestAction<Void> inviteSpeaker() {
        if (!(connectedChannel instanceof StageChannel)) {
            return new CompletedRestAction<>(getJDA(), null);
        }
        if (!getGuild().getSelfMember().hasPermission(connectedChannel, Permission.VOICE_MUTE_OTHERS)) {
            throw new InsufficientPermissionException(connectedChannel, Permission.VOICE_MUTE_OTHERS);
        }

        Route.CompiledRoute route = Route.Guilds.UPDATE_VOICE_STATE.compile(guild.getId(), getId());
        DataObject body = DataObject.empty()
                .put("channel_id", connectedChannel.getId())
                .put("suppress", false)
                .put("request_to_speak_timestamp", OffsetDateTime.now().toString());
        return new RestActionImpl<>(getJDA(), route, body);
    }

    @Override
    public boolean isMuted() {
        return (stateFlags & (FLAG_SELF_MUTED | FLAG_GUILD_MUTED)) != 0;
    }

    @Override
    public boolean isDeafened() {
        return (stateFlags & (FLAG_SELF_DEAFENED | FLAG_GUILD_DEAFENED)) != 0;
    }

    @Override
    public boolean isGuildMuted() {
        return (stateFlags & FLAG_GUILD_MUTED) != 0;
    }

    public GuildVoiceStateImpl setGuildMuted(boolean guildMuted) {
        return setFlag(FLAG_GUILD_MUTED, guildMuted);
    }

    @Override
    public boolean isGuildDeafened() {
        return (stateFlags & FLAG_GUILD_DEAFENED) != 0;
    }

    public GuildVoiceStateImpl setGuildDeafened(boolean guildDeafened) {
        return setFlag(FLAG_GUILD_DEAFENED, guildDeafened);
    }

    @Override
    public boolean isSuppressed() {
        return (stateFlags & FLAG_SUPPRESSED) != 0;
    }

    public GuildVoiceStateImpl setSuppressed(boolean suppressed) {
        return setFlag(FLAG_SUPPRESSED, suppressed);
    }

    @Override
    public boolean isStream() {
        return (stateFlags & FLAG_STREAM) != 0;
    }

    public GuildVoiceStateImpl setStream(boolean stream) {
        return setFlag(FLAG_STREAM, stream);
    }

    @Override
    public boolean isSendingVideo() {
        return (stateFlags & FLAG_VIDEO) != 0;
    }

    // -- Setters --

    @Override
    public AudioChannelUnion getChannel() {
        return (AudioChannelUnion) connectedChannel;
    }

    @Nonnull
    @Override
    public Guild getGuild() {
        // The held instance stays the cached one until the guild is detached, this avoids a global lookup
        if (guild instanceof GuildImpl impl && !impl.isDetached()) {
            return impl;
        }
        Guild realGuild = guild.getJDA().getGuildById(guild.getIdLong());
        if (realGuild != null) {
            guild = realGuild;
        }
        return guild;
    }

    @Nonnull
    @Override
    public Member getMember() {
        Member realMember = getGuild().getMemberById(member.getIdLong());
        if (realMember != null) {
            member = realMember;
        }
        return member;
    }

    public void setMember(Member member) {
        this.member = member;
    }

    @Override
    public boolean inAudioChannel() {
        return getChannel() != null;
    }

    @Override
    public long getIdLong() {
        return member.getIdLong();
    }

    @Override
    public int hashCode() {
        return member.hashCode();
    }

    @Override
    public boolean equals(Object obj) {
        if (obj == this) {
            return true;
        }
        if (!(obj instanceof GuildVoiceState)) {
            return false;
        }
        GuildVoiceState oStatus = (GuildVoiceState) obj;
        return member.equals(oStatus.getMember());
    }

    @Override
    public String toString() {
        return new EntityString(this)
                .addMetadata("member", getMember()) // Guild metadata is included in Member metadata
                .toString();
    }

    public GuildVoiceStateImpl updateConnectedChannel(AudioChannel connectedChannel) {
        this.connectedChannel = connectedChannel;
        ((GuildImpl) guild).handleVoiceStateUpdate(this);
        return this;
    }

    public GuildVoiceStateImpl setVideo(boolean video) {
        return setFlag(FLAG_VIDEO, video);
    }
}
