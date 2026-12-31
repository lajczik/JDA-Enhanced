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

package net.dv8tion.jda.internal.entities.channel.concrete;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.PermissionOverride;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.*;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.managers.channel.concrete.CategoryManager;
import net.dv8tion.jda.api.requests.restaction.ChannelAction;
import net.dv8tion.jda.api.requests.restaction.order.CategoryOrderAction;
import net.dv8tion.jda.internal.entities.GuildImpl;
import net.dv8tion.jda.internal.entities.channel.middleman.AbstractGuildChannelImpl;
import net.dv8tion.jda.internal.entities.channel.mixin.concrete.CategoryMixin;
import net.dv8tion.jda.internal.managers.channel.concrete.CategoryManagerImpl;
import net.dv8tion.jda.internal.utils.CopyOnWriteLong2ObjectMap;
import net.dv8tion.jda.internal.utils.PermissionUtil;

import javax.annotation.Nonnull;

public class CategoryImpl extends AbstractGuildChannelImpl<CategoryImpl>
        implements Category, CategoryMixin<CategoryImpl> {
    private volatile CopyOnWriteLong2ObjectMap<PermissionOverride> overrides;

    private int position;

    public CategoryImpl(long id, GuildImpl guild) {
        super(id, guild);
    }

    @Override
    public boolean isDetached() {
        return false;
    }

    @Nonnull
    @Override
    public GuildImpl getGuild() {
        return (GuildImpl) super.getGuild();
    }

    @Nonnull
    @Override
    public ChannelType getType() {
        return ChannelType.CATEGORY;
    }

    @Override
    public int getPositionRaw() {
        return position;
    }

    @Nonnull
    @Override
    public ChannelAction<TextChannel> createTextChannel(@Nonnull String name) {
        ChannelAction<TextChannel> action = getGuild().createTextChannel(name, this);
        return trySync(action);
    }

    @Nonnull
    @Override
    public ChannelAction<NewsChannel> createNewsChannel(@Nonnull String name) {
        ChannelAction<NewsChannel> action = getGuild().createNewsChannel(name, this);
        return trySync(action);
    }

    @Nonnull
    @Override
    public ChannelAction<VoiceChannel> createVoiceChannel(@Nonnull String name) {
        ChannelAction<VoiceChannel> action = getGuild().createVoiceChannel(name, this);
        return trySync(action);
    }

    @Nonnull
    @Override
    public ChannelAction<StageChannel> createStageChannel(@Nonnull String name) {
        ChannelAction<StageChannel> action = getGuild().createStageChannel(name, this);
        return trySync(action);
    }

    @Nonnull
    @Override
    public ChannelAction<ForumChannel> createForumChannel(@Nonnull String name) {
        ChannelAction<ForumChannel> action = getGuild().createForumChannel(name, this);
        return trySync(action);
    }

    @Nonnull
    @Override
    public ChannelAction<MediaChannel> createMediaChannel(@Nonnull String name) {
        ChannelAction<MediaChannel> action = getGuild().createMediaChannel(name, this);
        return trySync(action);
    }

    @Nonnull
    @Override
    public CategoryOrderAction modifyTextChannelPositions() {
        return getGuild().modifyTextChannelPositions(this);
    }

    @Nonnull
    @Override
    public CategoryOrderAction modifyVoiceChannelPositions() {
        return getGuild().modifyVoiceChannelPositions(this);
    }

    @Nonnull
    @Override
    public ChannelAction<Category> createCopy() {
        return createCopy(getGuild());
    }

    @Nonnull
    @Override
    public CategoryManager getManager() {
        return new CategoryManagerImpl(this);
    }

    @Override
    public Long2ObjectMap<PermissionOverride> getPermissionOverrideMap() {
        CopyOnWriteLong2ObjectMap<PermissionOverride> map = this.overrides;
        if (map == null) {
            synchronized (this) {
                map = this.overrides;
                if (map == null) {
                    this.overrides = map = new CopyOnWriteLong2ObjectMap<>();
                }
            }
        }
        return map;
    }

    @Override
    public Long2ObjectMap<PermissionOverride> getPermissionOverrideMapReadOnly() {
        CopyOnWriteLong2ObjectMap<PermissionOverride> map = this.overrides;
        return map != null ? map.snapshot() : Long2ObjectMaps.emptyMap();
    }

    @Override
    public CategoryImpl setPosition(int position) {
        this.position = position;
        if (!isDetached()) {
            getGuild().getChannelView().refreshCachedLists();
        }
        return this;
    }

    private <T extends GuildChannel> ChannelAction<T> trySync(ChannelAction<T> action) {
        Member selfMember = getGuild().getSelfMember();
        if (!selfMember.canSync(this)) {
            long botPerms = PermissionUtil.getEffectivePermission(this, selfMember);
            for (PermissionOverride override : getPermissionOverrides()) {
                long perms = override.getDeniedRaw() | override.getAllowedRaw();
                if ((perms & ~botPerms) != 0) {
                    return action;
                }
            }
        }
        return action.syncPermissionOverrides();
    }
}
