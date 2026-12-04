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

package net.dv8tion.jda.internal.utils.message;

import net.dv8tion.jda.api.components.MessageTopLevelComponent;
import net.dv8tion.jda.api.components.MessageTopLevelComponentUnion;
import net.dv8tion.jda.api.entities.IMentionable;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.utils.AttachedFile;
import net.dv8tion.jda.api.utils.FileUpload;
import net.dv8tion.jda.api.utils.messages.AbstractMessageBuilder;
import net.dv8tion.jda.api.utils.messages.MessageRequest;

import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

@SuppressWarnings({"unchecked", "ResultOfMethodCallIgnored"})
public interface AbstractMessageBuilderMixin<R extends MessageRequest<R>, B extends AbstractMessageBuilder<?, B>>
        extends MessageRequest<R> {
    B getBuilder();

    @Nonnull
    @Override
    default R setContent(@Nullable String content) {
        getBuilder().setContent(content);
        return (R) this;
    }

    @Nonnull
    @Override
    default String getContent() {
        return getBuilder().getContent();
    }

    @Nonnull
    @Override
    default R setEmbeds(@Nonnull Collection<? extends MessageEmbed> embeds) {
        getBuilder().setEmbeds(embeds);
        return (R) this;
    }

    @Nonnull
    @Override
    default List<MessageEmbed> getEmbeds() {
        return getBuilder().getEmbeds();
    }

    @Nonnull
    @Override
    default R setComponents(@Nonnull Collection<? extends MessageTopLevelComponent> components) {
        getBuilder().setComponents(components);
        return (R) this;
    }

    @Nonnull
    @Override
    default R useComponentsV2(boolean use) {
        getBuilder().useComponentsV2(use);
        return (R) this;
    }

    @Nonnull
    @Override
    default List<MessageTopLevelComponentUnion> getComponents() {
        return getBuilder().getComponents();
    }

    @Override
    default boolean isUsingComponentsV2() {
        return getBuilder().isUsingComponentsV2();
    }

    @Nonnull
    @Override
    default R setSuppressEmbeds(boolean suppress) {
        getBuilder().setSuppressEmbeds(suppress);
        return (R) this;
    }

    @Override
    default boolean isSuppressEmbeds() {
        return getBuilder().isSuppressEmbeds();
    }

    @Nonnull
    @Override
    default R setFiles(@Nullable Collection<? extends FileUpload> files) {
        getBuilder().setFiles(files);
        return (R) this;
    }

    @Nonnull
    @Override
    default List<? extends AttachedFile> getAttachments() {
        return getBuilder().getAttachments();
    }

    @Nonnull
    @Override
    default R mentionRepliedUser(boolean mention) {
        getBuilder().mentionRepliedUser(mention);
        return (R) this;
    }

    @Nonnull
    @Override
    default R setAllowedMentions(@Nullable Collection<Message.MentionType> allowedMentions) {
        getBuilder().setAllowedMentions(allowedMentions);
        return (R) this;
    }

    @Nonnull
    @Override
    default R setMentions(@Nullable Collection<? extends IMentionable> mentions) {
        getBuilder().setMentions(mentions);
        return (R) this;
    }

    @Nonnull
    @Override
    default R setMentionedUsers(@Nullable Collection<String> userIds) {
        getBuilder().setMentionedUsers(userIds);
        return (R) this;
    }

    @Nonnull
    @Override
    default R setMentionedRoles(@Nullable Collection<String> roleIds) {
        getBuilder().setMentionedRoles(roleIds);
        return (R) this;
    }

    @Nonnull
    @Override
    default R addMentionedUsers(@Nonnull Collection<String> userIds) {
        getBuilder().addMentionedUsers(userIds);
        return (R) this;
    }

    @Nonnull
    @Override
    default R addMentionedRoles(@Nonnull Collection<String> roleIds) {
        getBuilder().addMentionedRoles(roleIds);
        return (R) this;
    }

    @Nonnull
    @Override
    default R addMentions(@Nonnull Collection<? extends IMentionable> mentions) {
        getBuilder().addMentions(mentions);
        return (R) this;
    }

    @Nonnull
    @Override
    @Deprecated(since = "6.7.0-enhanced")
    default R mention(@Nonnull Collection<? extends IMentionable> mentions) {
        return addMentions(mentions);
    }

    @Nonnull
    @Override
    @Deprecated(since = "6.7.0-enhanced")
    default R mentionUsers(@Nonnull Collection<String> userIds) {
        return addMentionedUsers(userIds);
    }

    @Nonnull
    @Override
    @Deprecated(since = "6.7.0-enhanced")
    default R mentionRoles(@Nonnull Collection<String> roleIds) {
        return addMentionedRoles(roleIds);
    }

    @Nonnull
    @Override
    default Set<String> getMentionedUsers() {
        return getBuilder().getMentionedUsers();
    }

    @Nonnull
    @Override
    default Set<String> getMentionedRoles() {
        return getBuilder().getMentionedRoles();
    }

    @Nonnull
    @Override
    default EnumSet<Message.MentionType> getAllowedMentions() {
        return getBuilder().getAllowedMentions();
    }

    @Override
    default boolean isMentionRepliedUser() {
        return getBuilder().isMentionRepliedUser();
    }
}
