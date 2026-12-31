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
    private final Long2ObjectMap<Object> resolvedMentions;
    private final LongSet roleMentionMap;

    public MessageMentionsImpl(
            JDAImpl jda,
            GuildImpl guild,
            String content,
            boolean mentionsEveryone,
            DataArray userMentions,
            DataArray roleMentions) {
        super(content, jda, guild, mentionsEveryone);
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

        int userLen = userMentions.length();
        if (userLen == 0) {
            this.resolvedMentions = Long2ObjectMaps.emptyMap();
            this.mentionedMembers = List.of();
            this.mentionedUsers = List.of();
            return;
        }

        Long2ObjectMap<DataObject> rawMentions = new Long2ObjectOpenHashMap<>(userLen);
        for (int i = 0; i < userLen; i++) {
            DataObject obj = userMentions.getObject(i);
            if (obj.isNull("member")) {
                rawMentions.put(obj.getUnsignedLong("id"), obj.put("is_member", false));
                continue;
            }

            DataObject member = obj.getObject("member");
            obj.remove("member");
            member.put("user", obj).put("is_member", true);
            rawMentions.put(obj.getUnsignedLong("id"), member);
        }

        EntityBuilder entityBuilder = jda.getEntityBuilder();
        Long2ObjectOpenHashMap<Object> resolved = new Long2ObjectOpenHashMap<>(userLen);

        if (guild != null) {
            LongSet unseen = new LongOpenHashSet(rawMentions.keySet());
            List<Member> members = processMentions(
                    Message.MentionType.USER,
                    false,
                    (matcher) -> {
                        long id = Long.parseUnsignedLong(matcher.group(1));
                        if (!unseen.remove(id)) {
                            return null;
                        }
                        DataObject member = rawMentions.get(id);
                        return member != null && member.getBoolean("is_member")
                                ? entityBuilder.createMember(guild, member)
                                : null;
                    },
                    Collectors.toCollection(ArrayList::new));

            for (LongIterator iter = unseen.iterator(); iter.hasNext(); ) {
                DataObject mention = rawMentions.get(iter.nextLong());
                if (mention != null && mention.getBoolean("is_member")) {
                    members.add(0, entityBuilder.createMember(guild, mention));
                }
            }

            for (int i = 0; i < members.size(); i++) {
                MemberImpl m = (MemberImpl) members.get(i);
                entityBuilder.updateMemberCache(m);
                resolved.put(m.getIdLong(), m);
            }
            this.mentionedMembers = members.isEmpty() ? List.of() : List.copyOf(members);
        }

        for (Long2ObjectMap.Entry<DataObject> entry : rawMentions.long2ObjectEntrySet()) {
            long id = entry.getLongKey();
            if (!resolved.containsKey(id)) {
                DataObject mention = entry.getValue();
                User user = mention.getBoolean("is_member")
                        ? entityBuilder.createUser(mention.getObject("user"))
                        : entityBuilder.createUser(mention);
                resolved.put(id, user);
            }
        }
        this.resolvedMentions = resolved;
    }

    @Nonnull
    @Override
    public List<Member> getMembers() {
        // These are already resolved by the constructor
        List<Member> mentions = this.mentionedMembers;
        return guild == null || mentions == null ? List.of() : mentions;
    }

    @Nonnull
    @Override
    public List<User> getUsers() {
        List<User> mentions = this.mentionedUsers;
        if (mentions == null) {
            synchronized (this) {
                mentions = this.mentionedUsers;
                if (mentions == null) {
                    this.mentionedUsers = mentions = createUsers();
                }
            }
        }
        return mentions;
    }

    private List<User> createUsers() {
        if (resolvedMentions.isEmpty()) {
            return List.of();
        }

        LongSet unseen = new LongOpenHashSet(resolvedMentions.keySet());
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
            Object entry = resolvedMentions.get(iter.nextLong());
            User user = entry instanceof Member m ? m.getUser() : (User) entry;
            if (user != null) {
                users.add(0, user);
            }
        }

        return users.isEmpty() ? List.of() : List.copyOf(users);
    }

    @Nonnull
    @Override
    public synchronized List<Role> getRoles() {
        if (guild == null || roleMentionMap.isEmpty()) {
            return List.of();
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
        Object entry = resolvedMentions.get(userId);
        return entry instanceof Member m ? m.getUser() : (User) entry;
    }

    @Override
    protected Member matchMember(Matcher matcher) {
        long id = Long.parseUnsignedLong(matcher.group(1));
        Object entry = resolvedMentions.get(id);
        return entry instanceof Member m ? m : null;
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
        return resolvedMentions.containsKey(mentionable.getIdLong());
    }
}
