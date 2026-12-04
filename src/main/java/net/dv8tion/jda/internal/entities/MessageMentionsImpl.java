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

import it.unimi.dsi.fastutil.longs.*;
import net.dv8tion.jda.api.entities.*;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.utils.MiscUtil;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.entities.mentions.AbstractMentions;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.stream.Collectors;

import javax.annotation.Nonnull;

public class MessageMentionsImpl extends AbstractMentions {
    private final Long2ObjectMap<DataObject> userMentionMap;
    private final LongSet roleMentionMap;

    public MessageMentionsImpl(
            JDAImpl jda,
            GuildImpl guild,
            String content,
            boolean mentionsEveryone,
            DataArray userMentions,
            DataArray roleMentions) {
        super(content, jda, guild, mentionsEveryone);
        int userLen = userMentions.length();
        this.userMentionMap = userLen == 0 ? Long2ObjectMaps.emptyMap() : new Long2ObjectOpenHashMap<>(userLen);
        int roleLen = roleMentions.length();
        if (roleLen == 0) {
            this.roleMentionMap = LongSets.emptySet();
        } else {
            LongOpenHashSet roles = new LongOpenHashSet(roleLen);
            for (int i = 0; i < roleLen; i++) {
                roles.add(roleMentions.getUnsignedLong(i));
            }
            this.roleMentionMap = roles;
        }

        for (int i = 0; i < userLen; i++) {
            DataObject obj = userMentions.getObject(i);
            if (obj.isNull("member")) {
                this.userMentionMap.put(obj.getUnsignedLong("id"), obj.put("is_member", false));
                continue;
            }

            DataObject member = obj.getObject("member");
            obj.remove("member");
            member.put("user", obj).put("is_member", true);
            this.userMentionMap.put(obj.getUnsignedLong("id"), member);
        }

        // Eager parsing member mentions for caching purposes
        getMembers();
    }

    @Nonnull
    @Override
    public synchronized List<Member> getMembers() {
        if (guild == null) {
            return List.of();
        }
        if (mentionedMembers != null) {
            return mentionedMembers;
        }
        if (userMentionMap.isEmpty()) {
            return mentionedMembers = List.of();
        }

        // Parse members from mentions array in order of appearance
        EntityBuilder entityBuilder = jda.getEntityBuilder();
        LongSet unseen = new LongOpenHashSet(userMentionMap.keySet());
        List<Member> members = processMentions(
                Message.MentionType.USER,
                false,
                (matcher) -> {
                    if (unseen.remove(Long.parseUnsignedLong(matcher.group(1)))) {
                        return matchMember(matcher);
                    }
                    return null;
                },
                Collectors.toCollection(ArrayList::new));

        // Add reply mentions at beginning
        for (LongIterator iter = unseen.iterator(); iter.hasNext(); ) {
            DataObject mention = userMentionMap.get(iter.nextLong());
            if (mention.getBoolean("is_member")) {
                members.add(0, entityBuilder.createMember((GuildImpl) guild, mention));
            }
        }

        // Update member cache
        for (int i = 0; i < members.size(); i++) {
            entityBuilder.updateMemberCache((MemberImpl) members.get(i));
        }

        return mentionedMembers = List.copyOf(members);
    }

    @Nonnull
    @Override
    public synchronized List<User> getUsers() {
        if (mentionedUsers != null) {
            return mentionedUsers;
        }
        if (userMentionMap.isEmpty()) {
            return mentionedUsers = List.of();
        }

        // Parse members from mentions array in order of appearance
        EntityBuilder entityBuilder = jda.getEntityBuilder();
        LongSet unseen = new LongOpenHashSet(userMentionMap.keySet());
        List<User> users = processMentions(
                Message.MentionType.USER,
                false,
                (matcher) -> {
                    if (unseen.remove(Long.parseUnsignedLong(matcher.group(1)))) {
                        return matchUser(matcher);
                    }
                    return null;
                },
                Collectors.toCollection(ArrayList::new));

        // Add reply mentions at beginning
        for (LongIterator iter = unseen.iterator(); iter.hasNext(); ) {
            DataObject mention = userMentionMap.get(iter.nextLong());
            if (mention.getBoolean("is_member")) {
                users.add(0, entityBuilder.createUser(mention.getObject("user")));
            } else {
                users.add(0, entityBuilder.createUser(mention));
            }
        }

        return mentionedUsers = List.copyOf(users);
    }

    @Nonnull
    @Override
    public synchronized List<Role> getRoles() {
        if (guild == null || roleMentionMap.isEmpty()) {
            return mentionedRoles = List.of();
        }
        if (mentionedRoles != null) {
            return mentionedRoles;
        }
        return mentionedRoles =
                processMentions(Message.MentionType.ROLE, true, this::matchRole, Collectors.toUnmodifiableList());
    }

    @Override
    protected User matchUser(Matcher matcher) {
        long userId = MiscUtil.parseSnowflake(matcher.group(1));
        DataObject mention = userMentionMap.get(userId);
        if (mention == null) {
            return null;
        }
        if (!mention.getBoolean("is_member")) {
            return jda.getEntityBuilder().createUser(mention);
        }
        Member member = matchMember(matcher);
        return member == null ? null : member.getUser();
    }

    @Override
    protected Member matchMember(Matcher matcher) {
        long id = Long.parseUnsignedLong(matcher.group(1));
        DataObject member = userMentionMap.get(id);
        return member != null && member.getBoolean("is_member")
                ? jda.getEntityBuilder().createMember((GuildImpl) guild, member)
                : null;
    }

    @Override
    protected GuildChannel matchChannel(Matcher matcher) {
        long channelId = MiscUtil.parseSnowflake(matcher.group(1));
        return getJDA().getGuildChannelById(channelId);
    }

    @Override
    protected Role matchRole(Matcher matcher) {
        long roleId = MiscUtil.parseSnowflake(matcher.group(1));
        if (!roleMentionMap.contains(roleId)) {
            return null;
        }
        if (guild != null) {
            return guild.getRoleById(roleId);
        } else {
            return getJDA().getRoleById(roleId);
        }
    }

    @Override
    protected boolean isUserMentioned(IMentionable mentionable) {
        return userMentionMap.containsKey(mentionable.getIdLong());
    }
}
