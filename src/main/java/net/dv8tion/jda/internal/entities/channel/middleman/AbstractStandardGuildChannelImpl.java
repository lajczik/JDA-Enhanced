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

package net.dv8tion.jda.internal.entities.channel.middleman;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.PermissionOverride;
import net.dv8tion.jda.internal.entities.GuildImpl;
import net.dv8tion.jda.internal.entities.channel.mixin.middleman.StandardGuildChannelMixin;
import net.dv8tion.jda.internal.utils.CopyOnWriteLong2ObjectMap;

public abstract class AbstractStandardGuildChannelImpl<T extends AbstractStandardGuildChannelImpl<T>>
        extends AbstractGuildChannelImpl<T> implements StandardGuildChannelMixin<T> {
    protected volatile CopyOnWriteLong2ObjectMap<PermissionOverride> overrides;

    protected long parentCategoryId;
    protected int position;

    public AbstractStandardGuildChannelImpl(long id, Guild guild) {
        super(id, guild);
    }

    @Override
    public long getParentCategoryIdLong() {
        return parentCategoryId;
    }

    @Override
    public int getPositionRaw() {
        return position;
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
    @SuppressWarnings("unchecked")
    public T setParentCategory(long parentCategoryId) {
        this.parentCategoryId = parentCategoryId;
        return (T) this;
    }

    @Override
    @SuppressWarnings("unchecked")
    public T setPosition(int position) {
        this.position = position;
        onPositionChange();
        return (T) this;
    }

    protected final void onPositionChange() {
        if (!isDetached()) {
            ((GuildImpl) getGuild()).getChannelView().refreshCachedLists();
        }
    }
}
