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

import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.events.guild.voice.*;
import net.dv8tion.jda.api.hooks.VoiceDispatchInterceptor;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.entities.GuildImpl;
import net.dv8tion.jda.internal.entities.GuildVoiceStateImpl;
import net.dv8tion.jda.internal.entities.MemberImpl;
import net.dv8tion.jda.internal.managers.AudioManagerImpl;
import net.dv8tion.jda.internal.requests.WebSocketClient;

import java.time.OffsetDateTime;
import java.util.Objects;

public class VoiceStateUpdateHandler extends SocketHandler {
    public VoiceStateUpdateHandler(JDAImpl api) {
        super(api);
    }

    @Override
    protected Long handleInternally(DataObject content, long responseNumber, DataObject allContent) {
        long guildId = content.getUnsignedLong("guild_id", 0L);
        if (guildId == 0L) {
            return null; // unhandled for calls
        }
        if (getJDA().getGuildSetupController().isLocked(guildId)) {
            return guildId;
        }

        if (content.isNull("member")) {
            WebSocketClient.LOG.debug("Discarding VOICE_STATE_UPDATE with missing member. JSON: {}", content);
            return null;
        }

        handleGuildVoiceState(content, guildId, responseNumber, allContent);
        return null;
    }

    private void handleGuildVoiceState(DataObject content, long guildId, long responseNumber, DataObject allContent) {
        long userId = content.getLong("user_id");
        long channelId = content.getUnsignedLong("channel_id", 0L);
        String sessionId = content.getString("session_id", null);
        boolean selfMuted = content.getBoolean("self_mute");
        boolean selfDeafened = content.getBoolean("self_deaf");
        boolean guildMuted = content.getBoolean("mute");
        boolean guildDeafened = content.getBoolean("deaf");
        boolean suppressed = content.getBoolean("suppress");
        boolean stream = content.getBoolean("self_stream");
        boolean video = content.getBoolean("self_video", false);

        GuildImpl guild = (GuildImpl) getJDA().getGuildById(guildId);
        if (guild == null) {
            getJDA().getEventCache().cache(EventCache.Type.GUILD, guildId, responseNumber, allContent, this::handle);
            EventCache.LOG.debug(
                    "Received a VOICE_STATE_UPDATE for a Guild that has yet to be cached. JSON: {}", content);
            return;
        }

        AudioChannel channel = null;
        if (channelId != 0L) {
            channel = (AudioChannel) guild.getGuildChannelById(channelId);
        }

        if (channel == null && channelId != 0L) {
            getJDA().getEventCache()
                    .cache(EventCache.Type.CHANNEL, channelId, responseNumber, allContent, this::handle);
            EventCache.LOG.debug(
                    "Received VOICE_STATE_UPDATE for an AudioChannel that has yet to be cached. JSON: {}", content);
            return;
        }

        DataObject memberJson = content.getObject("member");
        MemberImpl member = getJDA().getEntityBuilder().createMember(guild, memberJson);

        GuildVoiceStateImpl vState = member.getVoiceState();
        if (vState == null) {
            if (guild.shouldCacheVoiceState(userId)) {
                vState = new GuildVoiceStateImpl(member);
            } else {
                return;
            }
        }

        vState.setSessionId(sessionId); // Cant really see a reason for an event for this
        VoiceDispatchInterceptor voiceInterceptor = getJDA().getVoiceInterceptor();
        boolean isSelf = userId == getJDA().getSelfUser().getIdLong();

        boolean wasMute = vState.isMuted();
        boolean wasDeaf = vState.isDeafened();
        boolean changed = false;
        boolean leftChannel = false;

        if (selfMuted != vState.isSelfMuted()) {
            vState.setSelfMuted(selfMuted);
            changed = true;
            getJDA().handleEvent(new GuildVoiceSelfMuteEvent(getJDA(), responseNumber, member, selfMuted));
        }
        if (selfDeafened != vState.isSelfDeafened()) {
            vState.setSelfDeafened(selfDeafened);
            changed = true;
            getJDA().handleEvent(new GuildVoiceSelfDeafenEvent(getJDA(), responseNumber, member, selfDeafened));
        }
        if (guildMuted != vState.isGuildMuted()) {
            vState.setGuildMuted(guildMuted);
            changed = true;
            getJDA().handleEvent(new GuildVoiceGuildMuteEvent(getJDA(), responseNumber, member, guildMuted));
        }
        if (guildDeafened != vState.isGuildDeafened()) {
            vState.setGuildDeafened(guildDeafened);
            changed = true;
            getJDA().handleEvent(new GuildVoiceGuildDeafenEvent(getJDA(), responseNumber, member, guildDeafened));
        }
        if (suppressed != vState.isSuppressed()) {
            vState.setSuppressed(suppressed);
            changed = true;
            getJDA().handleEvent(new GuildVoiceSuppressEvent(getJDA(), responseNumber, member, suppressed));
        }
        if (stream != vState.isStream()) {
            vState.setStream(stream);
            changed = true;
            getJDA().handleEvent(new GuildVoiceStreamEvent(getJDA(), responseNumber, member, stream));
        }
        if (video != vState.isSendingVideo()) {
            vState.setVideo(video);
            changed = true;
            getJDA().handleEvent(new GuildVoiceVideoEvent(getJDA(), responseNumber, member, video));
        }
        if (wasMute != vState.isMuted()) {
            getJDA().handleEvent(new GuildVoiceMuteEvent(getJDA(), responseNumber, member, vState.isMuted()));
        }
        if (wasDeaf != vState.isDeafened()) {
            getJDA().handleEvent(new GuildVoiceDeafenEvent(getJDA(), responseNumber, member, vState.isDeafened()));
        }
        String requestToSpeak = content.getString("request_to_speak_timestamp", null);
        OffsetDateTime requestToSpeakTime = requestToSpeak == null ? null : OffsetDateTime.parse(requestToSpeak);
        long requestToSpeakTimestamp =
                requestToSpeakTime == null ? 0L : requestToSpeakTime.toInstant().toEpochMilli();
        if (requestToSpeakTimestamp != vState.getRequestToSpeak()) {
            OffsetDateTime oldRequestToSpeak = vState.getRequestToSpeakTimestamp();
            vState.setRequestToSpeak(requestToSpeakTime);
            getJDA().handleEvent(new GuildVoiceRequestToSpeakEvent(
                    getJDA(), responseNumber, member, oldRequestToSpeak, requestToSpeakTime));
        }

        AudioChannel oldChannel = vState.getChannel();
        if (!Objects.equals(channel, oldChannel)) {
            vState.updateConnectedChannel(channel);
            changed = true;

            if (oldChannel != null && channel == null) {
                if (isSelf) {
                    getJDA().getDirectAudioController().update(guild, null);
                }
                leftChannel = true;
            } else if (oldChannel != null && isSelf && voiceInterceptor == null) {
                AudioManagerImpl mng =
                        (AudioManagerImpl) getJDA().getAudioManagersView().get(guildId);
                // If the currently connected account is the one that is being moved
                if (mng != null && mng.isConnected()) {
                    mng.setConnectedChannel(channel);
                    getJDA().getDirectAudioController().update(guild, channel);
                }
            }

            getJDA().getEntityBuilder().updateMemberCache(member, leftChannel && memberJson.isNull("joined_at"));
            getJDA().handleEvent(new GuildVoiceUpdateEvent(getJDA(), responseNumber, member, oldChannel));
        } else if (changed) {
            getJDA().getEntityBuilder().updateMemberCache(member);
        }

        if (isSelf && voiceInterceptor != null) {
            if (voiceInterceptor.onVoiceStateUpdate(
                    new VoiceDispatchInterceptor.VoiceStateUpdate(channel, vState, allContent))) {
                getJDA().getDirectAudioController().update(guild, channel);
            }
        }

        if (isSelf) {
            guild.updateRequestToSpeak();
        }
    }
}
