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

package net.dv8tion.jda.internal.entities.emoji;

import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.emoji.*;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException;
import net.dv8tion.jda.api.managers.CustomEmojiManager;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.Route;
import net.dv8tion.jda.api.requests.restaction.AuditableRestAction;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.entities.GuildImpl;
import net.dv8tion.jda.internal.managers.CustomEmojiManagerImpl;
import net.dv8tion.jda.internal.requests.DeferredRestAction;
import net.dv8tion.jda.internal.requests.RestActionImpl;
import net.dv8tion.jda.internal.requests.restaction.AuditableRestActionImpl;
import net.dv8tion.jda.internal.utils.EntityString;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import javax.annotation.Nonnull;

public class RichCustomEmojiImpl implements RichCustomEmoji, EmojiUnion {
    private static final byte FLAG_MANAGED = 1 << 0;
    private static final byte FLAG_AVAILABLE = 1 << 1;
    private static final byte FLAG_ANIMATED = 1 << 2;

    private final long id;
    private volatile Set<Role> roles;

    private GuildImpl guild;
    private byte flags = FLAG_AVAILABLE;
    private String name;
    private User owner;

    public RichCustomEmojiImpl(long id, GuildImpl guild) {
        this.id = id;
        this.guild = guild;
    }

    @Nonnull
    @Override
    public Type getType() {
        return Type.CUSTOM;
    }

    @Nonnull
    @Override
    public String getAsReactionCode() {
        return name + ":" + id;
    }

    @Nonnull
    @Override
    public DataObject toData() {
        return DataObject.empty()
                .put("name", name)
                .put("animated", isAnimated())
                .put("id", id);
    }

    @Nonnull
    @Override
    public GuildImpl getGuild() {
        GuildImpl realGuild = (GuildImpl) guild.getJDA().getGuildById(guild.getIdLong());
        if (realGuild != null) {
            guild = realGuild;
        }
        return guild;
    }

    @Nonnull
    @Override
    public Set<Role> getRoles() {
        Set<Role> set = this.roles;
        if (set == null || set.isEmpty()) {
            return Set.of();
        }
        synchronized (set) {
            return Set.copyOf(set);
        }
    }

    @Nonnull
    @Override
    public String getName() {
        return name;
    }

    public RichCustomEmojiImpl setName(String name) {
        this.name = name;
        return this;
    }

    private RichCustomEmojiImpl setFlag(byte mask, boolean value) {
        if (value) {
            this.flags |= mask;
        } else {
            this.flags &= (byte) ~mask;
        }
        return this;
    }

    @Override
    public boolean isManaged() {
        return (flags & FLAG_MANAGED) != 0;
    }

    public RichCustomEmojiImpl setManaged(boolean val) {
        return setFlag(FLAG_MANAGED, val);
    }

    @Override
    public boolean isAvailable() {
        return (flags & FLAG_AVAILABLE) != 0;
    }

    public RichCustomEmojiImpl setAvailable(boolean available) {
        return setFlag(FLAG_AVAILABLE, available);
    }

    @Override
    public long getIdLong() {
        return id;
    }

    @Nonnull
    @Override
    public JDAImpl getJDA() {
        return guild.getJDA();
    }

    @Override
    public User getOwner() {
        return owner;
    }

    public RichCustomEmojiImpl setOwner(User user) {
        this.owner = user;
        return this;
    }

    @Nonnull
    @Override
    public CacheRestAction<User> retrieveOwner() {
        GuildImpl guild = getGuild();
        if (!guild.getSelfMember().hasPermission(Permission.MANAGE_GUILD_EXPRESSIONS)
                && !guild.getSelfMember().hasPermission(Permission.CREATE_GUILD_EXPRESSIONS)) {
            throw new InsufficientPermissionException(
                    guild,
                    Permission.MANAGE_GUILD_EXPRESSIONS,
                    "Cannot retrieve owner without either MANAGE_GUILD_EXPRESSIONS or CREATE_GUILD_EXPRESSIONS permissions");
        }
        JDAImpl api = getJDA();
        return new DeferredRestAction<>(api, User.class, this::getOwner, () -> {
            Route.CompiledRoute route = Route.Emojis.GET_EMOJI.compile(guild.getId(), getId());
            return new RestActionImpl<>(api, route, (response, request) -> {
                DataObject data = response.getObject();
                if (data.isNull("user")) { // user is not provided when permissions are missing
                    throw ErrorResponseException.create(ErrorResponse.MISSING_PERMISSIONS, response);
                }
                DataObject user = data.getObject("user");
                return this.owner = api.getEntityBuilder().createUser(user);
            });
        });
    }

    @Nonnull
    @Override
    public CustomEmojiManager getManager() {
        return new CustomEmojiManagerImpl(this);
    }

    // -- Setters --

    @Override
    public boolean isAnimated() {
        return (flags & FLAG_ANIMATED) != 0;
    }

    public RichCustomEmojiImpl setAnimated(boolean animated) {
        return setFlag(FLAG_ANIMATED, animated);
    }

    @Nonnull
    @Override
    public AuditableRestAction<Void> delete() {
        if (isManaged()) {
            throw new UnsupportedOperationException("You cannot delete a managed emoji!");
        }
        checkManagePermissions();

        Route.CompiledRoute route = Route.Emojis.DELETE_EMOJI.compile(getGuild().getId(), getId());
        return new AuditableRestActionImpl<>(getJDA(), route);
    }

    public void checkManagePermissions() {
        SelfMember selfMember = getGuild().getSelfMember();
        if (owner != null) {
            if (owner.getIdLong() == selfMember.getIdLong()) {
                checkCreateOrManagePermissions();
            } else {
                if (!selfMember.hasPermission(Permission.MANAGE_GUILD_EXPRESSIONS)) {
                    throw new InsufficientPermissionException(getGuild(), Permission.MANAGE_GUILD_EXPRESSIONS);
                }
            }
        } else {
            // We don't know if we own the emoji, let's assume we do
            checkCreateOrManagePermissions();
        }
    }

    private void checkCreateOrManagePermissions() {
        SelfMember selfMember = getGuild().getSelfMember();
        if (!selfMember.hasPermission(Permission.MANAGE_GUILD_EXPRESSIONS)
                && !selfMember.hasPermission(Permission.CREATE_GUILD_EXPRESSIONS)) {
            throw new InsufficientPermissionException(
                    guild,
                    Permission.MANAGE_GUILD_EXPRESSIONS,
                    "Managing a custom emoji requires either MANAGE_GUILD_EXPRESSIONS or CREATE_GUILD_EXPRESSIONS permissions");
        }
    }

    // -- Set Getter --

    public boolean hasRoles() {
        Set<Role> set = this.roles;
        return set != null && !set.isEmpty();
    }

    public Set<Role> getRoleSet() {
        Set<Role> set = this.roles;
        if (set == null) {
            synchronized (this) {
                set = this.roles;
                if (set == null) {
                    this.roles = set = Collections.synchronizedSet(HashSet.newHashSet(4));
                }
            }
        }
        return set;
    }

    public synchronized void clearRoles() {
        Set<Role> set = this.roles;
        if (set != null) {
            synchronized (set) {
                if (!set.isEmpty()) {
                    set.clear();
                }
            }
            this.roles = null;
        }
    }

    public void removeRole(Role role) {
        Set<Role> set = this.roles;
        if (set != null) {
            set.remove(role);
        }
    }

    // -- Object overrides --

    @Override
    public boolean equals(Object obj) {
        if (obj == this) {
            return true;
        }
        if (!(obj instanceof CustomEmoji other)) {
            return false;
        }
        return this.id == other.getIdLong();
    }

    @Override
    public int hashCode() {
        return Long.hashCode(id);
    }

    @Override
    public String toString() {
        return new EntityString(this).setName(name).toString();
    }

    public RichCustomEmojiImpl copy() {
        RichCustomEmojiImpl copy = new RichCustomEmojiImpl(id, getGuild())
                .setOwner(owner)
                .setManaged(isManaged())
                .setAnimated(isAnimated())
                .setAvailable(isAvailable())
                .setName(name);
        Set<Role> set = this.roles;
        if (set != null && !set.isEmpty()) {
            synchronized (set) {
                if (!set.isEmpty()) {
                    copy.getRoleSet().addAll(set);
                }
            }
        }
        return copy;
    }

    @Nonnull
    @Override
    public UnicodeEmoji asUnicode() {
        throw new IllegalStateException("Cannot convert CustomEmoji to UnicodeEmoji!");
    }

    @Nonnull
    @Override
    public CustomEmoji asCustom() {
        return this;
    }

    @Nonnull
    @Override
    public RichCustomEmoji asRich() {
        return this;
    }

    @Nonnull
    @Override
    public ApplicationEmoji asApplication() {
        throw new IllegalStateException("Cannot convert RichCustomEmoji to ApplicationEmoji!");
    }
}
