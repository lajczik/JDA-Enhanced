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

package net.dv8tion.jda.api.utils.messages;

import net.dv8tion.jda.api.entities.IMentionable;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.UserSnowflake;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.api.utils.data.SerializableData;
import net.dv8tion.jda.internal.utils.Checks;
import net.dv8tion.jda.internal.utils.Helpers;

import java.util.Collection;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Set;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

class AllowedMentionsData implements SerializableData {
    private static final EnumSet<Message.MentionType> ALL_MENTIONS = EnumSet.allOf(Message.MentionType.class);
    private static EnumSet<Message.MentionType> defaultParse = ALL_MENTIONS;
    private static boolean defaultMentionRepliedUser = true;
    private Set<String> mentionUsers;
    private Set<String> mentionRoles;
    private EnumSet<Message.MentionType> mentionParse;
    private boolean mentionRepliedUser;

    AllowedMentionsData() {
        this.mentionParse = defaultParse;
        this.mentionRepliedUser = defaultMentionRepliedUser;
    }

    private AllowedMentionsData(
            EnumSet<Message.MentionType> mentionParse,
            Set<String> mentionUsers,
            Set<String> mentionRoles,
            boolean mentionRepliedUser) {
        this.mentionParse = mentionParse;
        if (mentionUsers != null && !mentionUsers.isEmpty()) {
            this.mentionUsers = new HashSet<>(mentionUsers);
        }
        if (mentionRoles != null && !mentionRoles.isEmpty()) {
            this.mentionRoles = new HashSet<>(mentionRoles);
        }
        this.mentionRepliedUser = mentionRepliedUser;
    }

    @Nonnull
    public static EnumSet<Message.MentionType> getDefaultMentions() {
        return defaultParse.clone();
    }

    public static void setDefaultMentions(@Nullable Collection<Message.MentionType> allowedMentions) {
        defaultParse = allowedMentions == null
                ? ALL_MENTIONS // Default to all mentions enabled
                : Helpers.copyEnumSet(Message.MentionType.class, allowedMentions);
    }

    public static boolean isDefaultMentionRepliedUser() {
        return defaultMentionRepliedUser;
    }

    public static void setDefaultMentionRepliedUser(boolean mention) {
        defaultMentionRepliedUser = mention;
    }

    public void clear() {
        mentionParse = defaultParse;
        if (mentionUsers != null) {
            mentionUsers.clear();
        }
        if (mentionRoles != null) {
            mentionRoles.clear();
        }
        mentionRepliedUser = defaultMentionRepliedUser;
    }

    @Nonnull
    public AllowedMentionsData copy() {
        return new AllowedMentionsData(mentionParse, mentionUsers, mentionRoles, mentionRepliedUser);
    }

    public void mentionRepliedUser(boolean mention) {
        mentionRepliedUser = mention;
    }

    public void setMentions(@Nullable Collection<? extends IMentionable> mentions) {
        if (this.mentionUsers != null) {
            this.mentionUsers.clear();
        }
        if (this.mentionRoles != null) {
            this.mentionRoles.clear();
        }
        if (mentions != null) {
            addMentions(mentions);
        }
    }

    private Set<String> getOrCreateUsers() {
        if (mentionUsers == null) {
            mentionUsers = HashSet.newHashSet(4);
        }
        return mentionUsers;
    }

    private Set<String> getOrCreateRoles() {
        if (mentionRoles == null) {
            mentionRoles = HashSet.newHashSet(4);
        }
        return mentionRoles;
    }

    public void addMentions(@Nonnull Collection<? extends IMentionable> mentions) {
        Checks.noneNull(mentions, "Mentionables");
        for (IMentionable mentionable : mentions) {
            if (mentionable instanceof UserSnowflake) {
                getOrCreateUsers().add(mentionable.getId());
            } else if (mentionable instanceof Role) {
                getOrCreateRoles().add(mentionable.getId());
            }
        }
    }

    @Deprecated(since = "6.7.0-enhanced")
    public void mention(@Nonnull Collection<? extends IMentionable> mentions) {
        addMentions(mentions);
    }

    public void addMentionedUsers(@Nonnull Collection<String> userIds) {
        Checks.noneNull(userIds, "User Id");
        if (!userIds.isEmpty()) {
            getOrCreateUsers().addAll(userIds);
        }
    }

    public void addMentionedRoles(@Nonnull Collection<String> roleIds) {
        Checks.noneNull(roleIds, "Role Id");
        if (!roleIds.isEmpty()) {
            getOrCreateRoles().addAll(roleIds);
        }
    }

    @Nonnull
    public Set<String> getMentionedUsers() {
        return mentionUsers == null || mentionUsers.isEmpty() ? Set.of() : Set.copyOf(mentionUsers);
    }

    public void setMentionedUsers(@Nullable Collection<String> userIds) {
        if (this.mentionUsers != null) {
            this.mentionUsers.clear();
        }
        if (userIds != null) {
            addMentionedUsers(userIds);
        }
    }

    @Deprecated(since = "6.7.0-enhanced")
    public void mentionUsers(@Nonnull Collection<String> userIds) {
        addMentionedUsers(userIds);
    }

    @Deprecated(since = "6.7.0-enhanced")
    public void mentionRoles(@Nonnull Collection<String> roleIds) {
        addMentionedRoles(roleIds);
    }

    @Nonnull
    public Set<String> getMentionedRoles() {
        return mentionRoles == null || mentionRoles.isEmpty() ? Set.of() : Set.copyOf(mentionRoles);
    }

    public void setMentionedRoles(@Nullable Collection<String> roleIds) {
        if (this.mentionRoles != null) {
            this.mentionRoles.clear();
        }
        if (roleIds != null) {
            addMentionedRoles(roleIds);
        }
    }

    @Nonnull
    public EnumSet<Message.MentionType> getAllowedMentions() {
        return mentionParse.clone();
    }

    public void setAllowedMentions(@Nullable Collection<Message.MentionType> allowedMentions) {
        this.mentionParse = allowedMentions == null
                ? ALL_MENTIONS
                : Helpers.copyEnumSet(Message.MentionType.class, allowedMentions);
    }

    public boolean isMentionRepliedUser() {
        return mentionRepliedUser;
    }

    @Nonnull
    @Override
    public DataObject toData() {
        DataObject allowedMentionsObj = DataObject.empty(4);
        DataArray parsable = DataArray.empty(4);
        boolean hasUsers = mentionUsers != null && !mentionUsers.isEmpty();
        boolean hasRoles = mentionRoles != null && !mentionRoles.isEmpty();
        if (mentionParse != null) {
            if (!hasUsers && mentionParse.contains(Message.MentionType.USER)) {
                parsable.add(Message.MentionType.USER.getParseKey());
            }
            if (!hasRoles && mentionParse.contains(Message.MentionType.ROLE)) {
                parsable.add(Message.MentionType.ROLE.getParseKey());
            }
            if (mentionParse.contains(Message.MentionType.EVERYONE)) {
                parsable.add(Message.MentionType.EVERYONE.getParseKey());
            } else if (mentionParse.contains(Message.MentionType.HERE)) {
                parsable.add(Message.MentionType.HERE.getParseKey());
            }
        }
        if (hasUsers) {
            allowedMentionsObj.put("users", DataArray.fromCollection(mentionUsers));
        }
        if (hasRoles) {
            allowedMentionsObj.put("roles", DataArray.fromCollection(mentionRoles));
        }
        allowedMentionsObj.put("replied_user", mentionRepliedUser);
        return allowedMentionsObj.put("parse", parsable);
    }
}
