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

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.OnlineStatus;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.*;
import net.dv8tion.jda.api.entities.channel.attribute.IPermissionContainer;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.entities.channel.unions.DefaultGuildChannelUnion;
import net.dv8tion.jda.api.entities.emoji.RichCustomEmoji;
import net.dv8tion.jda.api.utils.MiscUtil;
import net.dv8tion.jda.api.utils.cache.CacheView;
import net.dv8tion.jda.internal.entities.channel.mixin.attribute.IPermissionContainerMixin;
import net.dv8tion.jda.internal.entities.mixin.MemberMixin;
import net.dv8tion.jda.internal.utils.Checks;
import net.dv8tion.jda.internal.utils.EntityString;
import net.dv8tion.jda.internal.utils.Helpers;
import net.dv8tion.jda.internal.utils.PermissionUtil;

import java.time.OffsetDateTime;
import java.util.*;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

public class MemberImpl implements Member, MemberMixin<MemberImpl> {
    // Layout of the packed "meta" field: 42 bits join timestamp (epoch millis) | 21 bits member flags | 1 bit pending
    private static final long PENDING_BIT = 1L;
    private static final int FLAGS_SHIFT = 1;
    private static final int FLAGS_BITS = 21;
    private static final int INLINE_FLAGS_MASK = (1 << FLAGS_BITS) - 1;
    private static final int JOIN_DATE_SHIFT = FLAGS_SHIFT + FLAGS_BITS;
    private static final long JOIN_DATE_MASK = -1L << JOIN_DATE_SHIFT;
    private static final long MAX_JOIN_DATE = -1L >>> JOIN_DATE_SHIFT;
    private static final int FLAGS_MASK = ~(1 << 31);
    private static final Role[] EMPTY_ROLES = new Role[0];

    // Either null, Role[] (most members), or MemberExtras which then also holds the roles.
    // Every write must happen while holding the monitor of this instance.
    private volatile Object data;
    private volatile int roleOrderVersion;

    private GuildImpl guild;
    private User user;
    private long meta;

    public MemberImpl(GuildImpl guild, User user) {
        this.guild = guild;
        this.user = user;
    }

    @Nullable
    private MemberExtras extras() {
        return this.data instanceof MemberExtras e ? e : null;
    }

    @Nullable
    private Role[] roles() {
        Object d = this.data;
        if (d instanceof MemberExtras e) {
            return e.roles;
        }
        return (Role[]) d;
    }

    // Must be called while holding the monitor of this instance
    private void updateRoles(@Nullable Role[] roles) {
        MemberExtras e = extras();
        this.data = e == null
                ? roles
                : new MemberExtras(
                        roles, e.nickname, e.avatarId, e.bannerId, e.boostDate, e.timeOutEnd, e.overflowFlags);
    }

    @Override
    public boolean isDetached() {
        return false;
    }

    public MemberPresenceImpl getPresence() {
        CacheView.SimpleCacheView<MemberPresenceImpl> presences = guild.getPresenceView();
        return presences == null ? null : presences.get(getIdLong());
    }

    @Nonnull
    @Override
    public User getUser() {
        // Load user from cache if one exists,
        // ideally two members with the same id should wrap the same user object
        User realUser = getJDA().getUserById(user.getIdLong());
        if (realUser != null) {
            this.user = realUser;
        }
        return user;
    }

    @Nonnull
    @Override
    public GuildImpl getGuild() {
        // The held instance stays the cached one until the guild is detached, this avoids a global lookup
        GuildImpl current = guild;
        if (!current.isDetached()) {
            return current;
        }
        GuildImpl realGuild = (GuildImpl) user.getJDA().getGuildById(current.getIdLong());
        if (realGuild != null) {
            guild = realGuild;
        }
        return guild;
    }

    @Nonnull
    @Override
    public JDA getJDA() {
        return user.getJDA();
    }

    @Nonnull
    @Override
    public OffsetDateTime getTimeJoined() {
        if (hasTimeJoined()) {
            return Helpers.toOffset(meta >>> JOIN_DATE_SHIFT);
        }
        return getGuild().getTimeCreated();
    }

    @Override
    public boolean hasTimeJoined() {
        return (meta >>> JOIN_DATE_SHIFT) != 0;
    }

    @Nullable
    @Override
    public OffsetDateTime getTimeBoosted() {
        MemberExtras e = extras();
        return e != null && e.boostDate != 0 ? Helpers.toOffset(e.boostDate) : null;
    }

    @Override
    public boolean isBoosting() {
        MemberExtras e = extras();
        return e != null && e.boostDate != 0;
    }

    @Nullable
    @Override
    public OffsetDateTime getTimeOutEnd() {
        MemberExtras e = extras();
        return e != null && e.timeOutEnd != 0 ? Helpers.toOffset(e.timeOutEnd) : null;
    }

    @Override
    public MemberImpl setTimeOutEnd(long time) {
        MemberExtras e = extras();
        if (e == null) {
            if (time == 0) {
                return this;
            }
        } else if (e.timeOutEnd == time) {
            return this;
        }
        synchronized (this) {
            updateExtras(getNicknameLocked(), getAvatarIdLocked(), getBannerIdLocked(), getBoostDateLocked(), time);
        }
        return this;
    }

    @Override
    public boolean isTimedOut() {
        MemberExtras e = extras();
        return e != null && e.timeOutEnd > System.currentTimeMillis();
    }

    @Override
    public GuildVoiceStateImpl getVoiceState() {
        return guild.getVoiceState(this);
    }

    @Nonnull
    @Override
    public List<Activity> getActivities() {
        MemberPresenceImpl presence = getPresence();
        return presence == null ? List.of() : presence.getActivities();
    }

    @Nonnull
    @Override
    public OnlineStatus getOnlineStatus() {
        MemberPresenceImpl presence = getPresence();
        return presence == null ? OnlineStatus.OFFLINE : presence.getOnlineStatus();
    }

    @Nonnull
    @Override
    public OnlineStatus getOnlineStatus(@Nonnull ClientType type) {
        Checks.notNull(type, "Type");
        MemberPresenceImpl presence = getPresence();
        return presence == null ? OnlineStatus.OFFLINE : presence.getOnlineStatus(type);
    }

    @Nonnull
    @Override
    public EnumSet<ClientType> getActiveClients() {
        MemberPresenceImpl presence = getPresence();
        return presence == null ? EnumSet.noneOf(ClientType.class) : presence.getActiveClients();
    }

    @Override
    public String getNickname() {
        MemberExtras e = extras();
        return e != null ? e.nickname : null;
    }

    @Override
    public MemberImpl setNickname(String nickname) {
        MemberExtras e = extras();
        if (e == null) {
            if (nickname == null) {
                return this;
            }
        } else if (Objects.equals(e.nickname, nickname)) {
            return this;
        }
        synchronized (this) {
            updateExtras(
                    nickname, getAvatarIdLocked(), getBannerIdLocked(), getBoostDateLocked(), getTimeOutEndLocked());
        }
        return this;
    }

    @Override
    public String getAvatarId() {
        MemberExtras e = extras();
        return e != null ? e.avatarId : null;
    }

    @Override
    public MemberImpl setAvatarId(String avatarId) {
        MemberExtras e = extras();
        if (e == null) {
            if (avatarId == null) {
                return this;
            }
        } else if (Objects.equals(e.avatarId, avatarId)) {
            return this;
        }
        synchronized (this) {
            updateExtras(
                    getNicknameLocked(), avatarId, getBannerIdLocked(), getBoostDateLocked(), getTimeOutEndLocked());
        }
        return this;
    }

    @Override
    public String getBannerId() {
        MemberExtras e = extras();
        return e != null ? e.bannerId : null;
    }

    @Override
    public MemberImpl setBannerId(String bannerId) {
        MemberExtras e = extras();
        if (e == null) {
            if (bannerId == null) {
                return this;
            }
        } else if (Objects.equals(e.bannerId, bannerId)) {
            return this;
        }
        synchronized (this) {
            updateExtras(
                    getNicknameLocked(), getAvatarIdLocked(), bannerId, getBoostDateLocked(), getTimeOutEndLocked());
        }
        return this;
    }

    @Nonnull
    @Override
    public String getEffectiveName() {
        MemberExtras e = extras();
        String nick = e != null ? e.nickname : null;
        return nick != null ? nick : getUser().getEffectiveName();
    }

    private String getNicknameLocked() {
        MemberExtras e = extras();
        return e != null ? e.nickname : null;
    }

    private String getAvatarIdLocked() {
        MemberExtras e = extras();
        return e != null ? e.avatarId : null;
    }

    private String getBannerIdLocked() {
        MemberExtras e = extras();
        return e != null ? e.bannerId : null;
    }

    private long getBoostDateLocked() {
        MemberExtras e = extras();
        return e != null ? e.boostDate : 0L;
    }

    private long getTimeOutEndLocked() {
        MemberExtras e = extras();
        return e != null ? e.timeOutEnd : 0L;
    }

    // Must be called while holding the monitor of this instance
    private void updateExtras(String nickname, String avatarId, String bannerId, long boostDate, long timeOutEnd) {
        MemberExtras e = extras();
        updateExtras(nickname, avatarId, bannerId, boostDate, timeOutEnd, e != null ? e.overflowFlags : 0);
    }

    // Must be called while holding the monitor of this instance
    private void updateExtras(
            String nickname, String avatarId, String bannerId, long boostDate, long timeOutEnd, int overflowFlags) {
        Role[] roles = roles();
        if (nickname == null
                && avatarId == null
                && bannerId == null
                && boostDate == 0L
                && timeOutEnd == 0L
                && overflowFlags == 0) {
            this.data = roles;
            return;
        }
        this.data = new MemberExtras(roles, nickname, avatarId, bannerId, boostDate, timeOutEnd, overflowFlags);
    }

    private Role[] ensureRolesSorted(Role[] arr) {
        if (arr == null || arr.length <= 1) {
            return arr;
        }
        int curVer = getGuild().getRolePositionVersion();
        if (this.roleOrderVersion == curVer) {
            return arr;
        }
        synchronized (this) {
            arr = roles();
            if (arr == null || arr.length <= 1) {
                return arr;
            }
            curVer = getGuild().getRolePositionVersion();
            if (this.roleOrderVersion == curVer) {
                return arr;
            }
            boolean sorted = true;
            for (int i = 0, len = arr.length - 1; i < len; i++) {
                if (arr[i].compareTo(arr[i + 1]) < 0) {
                    sorted = false;
                    break;
                }
            }
            if (!sorted) {
                Role[] resorted = arr.clone();
                Arrays.sort(resorted, Comparator.reverseOrder());
                Role[] interned = getGuild().internRoles(resorted);
                arr = interned != null ? interned : resorted;
            } else {
                Role[] interned = getGuild().internRoles(arr);
                if (interned != null) {
                    arr = interned;
                }
            }
            this.roleOrderVersion = curVer;
            updateRoles(arr);
            return arr;
        }
    }

    @Nonnull
    @Override
    public List<Role> getRoles() {
        Role[] arr = ensureRolesSorted(roles());
        if (arr == null || arr.length == 0) {
            return List.of();
        }
        if (arr.length == 1) {
            return List.of(arr[0]);
        }
        return new ImmutableRoleList(arr);
    }

    public synchronized void setRoles(@Nullable Role[] newRoles) {
        GuildImpl g = getGuild();
        int ver = g.getRolePositionVersion();
        if (newRoles == null || newRoles.length == 0) {
            updateRoles(null);
            this.roleOrderVersion = ver;
            return;
        }
        if (newRoles.length == 1) {
            Role single = newRoles[0];
            this.roleOrderVersion = ver;
            updateRoles(single instanceof RoleImpl impl ? impl.asSingletonArray() : newRoles);
            return;
        }
        Arrays.sort(newRoles, Comparator.reverseOrder());
        this.roleOrderVersion = ver;
        Role[] interned = g.internRoles(newRoles);
        updateRoles(interned != null ? interned : newRoles);
    }

    @Nonnull
    @Override
    public Collection<Role> getUnsortedRoles() {
        Role[] arr = roles();
        if (arr == null || arr.length == 0) {
            return List.of();
        }
        if (arr.length == 1) {
            return List.of(arr[0]);
        }
        return new ImmutableRoleList(arr);
    }

    @Nonnull
    public Role[] getRolesArray() {
        Role[] arr = roles();
        return arr != null ? arr : EMPTY_ROLES;
    }

    @Nonnull
    public Role[] getSortedRolesArray() {
        Role[] arr = ensureRolesSorted(roles());
        return arr != null ? arr : EMPTY_ROLES;
    }

    @Override
    public boolean hasRole(long roleId) {
        return getRole(roleId) != null;
    }

    @Override
    public boolean hasRole(@Nonnull Role role) {
        Checks.notNull(role, "Role");
        return getRole(role.getIdLong()) != null;
    }

    @Override
    public boolean hasRole(@Nonnull String roleId) {
        return getRole(MiscUtil.parseSnowflake(roleId)) != null;
    }

    @Nullable
    @Override
    public Role getRole(long roleId) {
        Role[] arr = roles();
        if (arr == null) {
            return null;
        }
        for (int i = 0, len = arr.length; i < len; i++) {
            Role role = arr[i];
            if (role.getIdLong() == roleId) {
                return role;
            }
        }
        return null;
    }

    @Nullable
    @Override
    public Role getRole(@Nonnull String roleId) {
        return getRole(MiscUtil.parseSnowflake(roleId));
    }

    @Override
    public boolean hasAnyRole(@Nonnull long... roleIds) {
        Checks.notNull(roleIds, "Role IDs");
        if (roleIds.length == 0) {
            return false;
        }
        Role[] arr = roles();
        if (arr == null || arr.length == 0) {
            return false;
        }
        for (long roleId : roleIds) {
            for (int i = 0, len = arr.length; i < len; i++) {
                if (arr[i].getIdLong() == roleId) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public boolean hasAnyRole(@Nonnull Role... roles) {
        Checks.noneNull(roles, "Roles");
        if (roles.length == 0) {
            return false;
        }
        Role[] arr = roles();
        if (arr == null || arr.length == 0) {
            return false;
        }
        for (Role role : roles) {
            long roleId = role.getIdLong();
            for (int i = 0, len = arr.length; i < len; i++) {
                if (arr[i].getIdLong() == roleId) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public boolean hasAnyRole(@Nonnull Collection<Role> roles) {
        Checks.noneNull(roles, "Roles");
        if (roles.isEmpty()) {
            return false;
        }
        Role[] arr = roles();
        if (arr == null || arr.length == 0) {
            return false;
        }
        for (Role role : roles) {
            long roleId = role.getIdLong();
            for (int i = 0, len = arr.length; i < len; i++) {
                if (arr[i].getIdLong() == roleId) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public boolean hasAllRoles(@Nonnull long... roleIds) {
        Checks.notNull(roleIds, "Role IDs");
        if (roleIds.length == 0) {
            return true;
        }
        Role[] arr = roles();
        if (arr == null || arr.length < roleIds.length) {
            return false;
        }
        for (long roleId : roleIds) {
            boolean found = false;
            for (int i = 0, len = arr.length; i < len; i++) {
                if (arr[i].getIdLong() == roleId) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }

    @Override
    public boolean hasAllRoles(@Nonnull Role... roles) {
        Checks.noneNull(roles, "Roles");
        if (roles.length == 0) {
            return true;
        }
        Role[] arr = roles();
        if (arr == null || arr.length == 0) {
            return false;
        }
        for (Role role : roles) {
            long roleId = role.getIdLong();
            boolean found = false;
            for (int i = 0, len = arr.length; i < len; i++) {
                if (arr[i].getIdLong() == roleId) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }

    @Override
    public boolean hasAllRoles(@Nonnull Collection<Role> roles) {
        Checks.noneNull(roles, "Roles");
        if (roles.isEmpty()) {
            return true;
        }
        Role[] arr = roles();
        if (arr == null || arr.length == 0) {
            return false;
        }
        for (Role role : roles) {
            long roleId = role.getIdLong();
            boolean found = false;
            for (int i = 0, len = arr.length; i < len; i++) {
                if (arr[i].getIdLong() == roleId) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int getFlagsRaw() {
        int inline = (int) (meta >>> FLAGS_SHIFT) & INLINE_FLAGS_MASK;
        MemberExtras e = extras();
        return e != null ? inline | e.overflowFlags : inline;
    }

    @Nonnull
    @Override
    public EnumSet<Permission> getPermissions() {
        return Permission.getPermissions(PermissionUtil.getEffectivePermission(this));
    }

    @Nonnull
    @Override
    public EnumSet<Permission> getPermissions(@Nonnull GuildChannel channel) {
        Checks.notNull(channel, "Channel");
        if (!getGuild().equals(channel.getGuild())) {
            throw new IllegalArgumentException("Provided channel is not in the same guild as this member!");
        }

        return Permission.getPermissions(PermissionUtil.getEffectivePermission(channel, this));
    }

    @Nonnull
    @Override
    public EnumSet<Permission> getPermissionsExplicit() {
        return Permission.getPermissions(PermissionUtil.getExplicitPermission(this));
    }

    @Nonnull
    @Override
    public EnumSet<Permission> getPermissionsExplicit(@Nonnull GuildChannel channel) {
        return Permission.getPermissions(PermissionUtil.getExplicitPermission(channel, this));
    }

    @Override
    public boolean hasPermission(@Nonnull Permission... permissions) {
        return PermissionUtil.checkPermission(this, permissions);
    }

    @Override
    public boolean hasPermission(@Nonnull GuildChannel channel, @Nonnull Permission... permissions) {
        return PermissionUtil.checkPermission(channel, this, permissions);
    }

    @Nonnull
    @Override
    public RoleColors getColors() {
        Role[] arr = ensureRolesSorted(roles());
        if (arr == null || arr.length == 0) {
            return RoleColors.DEFAULT;
        }
        // arr is sorted highest-position-first, so the first non-default role color wins
        for (int i = 0, len = arr.length; i < len; i++) {
            Role role = arr[i];
            if (role.getColorRaw() != Role.DEFAULT_COLOR_RAW) {
                return role.getColors();
            }
        }
        return RoleColors.DEFAULT;
    }

    @Override
    public boolean canSync(@Nonnull IPermissionContainer channel) {
        Checks.notNull(channel, "Channel");
        Checks.check(channel.getGuild().equals(getGuild()), "Channels must be from the same guild!");
        long userPerms = PermissionUtil.getEffectivePermission(channel, this);
        if ((userPerms & Permission.MANAGE_PERMISSIONS.getRawValue()) == 0) {
            return false; // We can't manage permissions at all!
        }
        long channelPermissions = PermissionUtil.getExplicitPermission(channel, this, false);
        // If the user has ADMINISTRATOR or MANAGE_PERMISSIONS
        // then it can also set any other permission on the channel
        return ((userPerms & Permission.ADMINISTRATOR.getRawValue())
                        | (channelPermissions & Permission.MANAGE_PERMISSIONS.getRawValue()))
                != 0;
    }

    @Override
    public boolean canInteract(@Nonnull Member member) {
        return PermissionUtil.canInteract(this, member);
    }

    @Override
    public boolean canInteract(@Nonnull Role role) {
        return PermissionUtil.canInteract(this, role);
    }

    @Override
    public boolean canInteract(@Nonnull RichCustomEmoji emoji) {
        return PermissionUtil.canInteract(this, emoji);
    }

    @Override
    public boolean isOwner() {
        return this.user.getIdLong() == getGuild().getOwnerIdLong();
    }

    @Override
    public boolean canSync(@Nonnull IPermissionContainer targetChannel, @Nonnull IPermissionContainer syncSource) {
        Checks.notNull(targetChannel, "Channel");
        Checks.notNull(syncSource, "Channel");
        Checks.check(targetChannel.getGuild().equals(getGuild()), "Channels must be from the same guild!");
        Checks.check(syncSource.getGuild().equals(getGuild()), "Channels must be from the same guild!");
        long userPerms = PermissionUtil.getEffectivePermission(targetChannel, this);
        if ((userPerms & Permission.MANAGE_PERMISSIONS.getRawValue()) == 0) {
            return false; // We can't manage permissions at all!
        }
        long channelPermissions = PermissionUtil.getExplicitPermission(targetChannel, this, false);
        // If the user has ADMINISTRATOR or MANAGE_PERMISSIONS
        // then it can also set any other permission on the channel
        boolean hasLocalAdmin = ((userPerms & Permission.ADMINISTRATOR.getRawValue())
                        | (channelPermissions & Permission.MANAGE_PERMISSIONS.getRawValue()))
                != 0;
        if (hasLocalAdmin) {
            return true;
        }

        Long2ObjectMap<PermissionOverride> existingOverrides =
                ((IPermissionContainerMixin<?>) targetChannel).getPermissionOverrideMapReadOnly();
        for (PermissionOverride override : syncSource.getPermissionOverrides()) {
            PermissionOverride existing = existingOverrides.get(override.getIdLong());
            long allow = override.getAllowedRaw();
            long deny = override.getDeniedRaw();
            if (existing != null) {
                allow ^= existing.getAllowedRaw();
                deny ^= existing.getDeniedRaw();
            }
            // If any permissions changed that the user doesn't have in the channel,
            // they can't sync it :(
            if (((allow | deny) & ~userPerms) != 0) {
                return false;
            }
        }
        return true;
    }

    @Override
    public boolean isPending() {
        return (meta & PENDING_BIT) != 0;
    }

    @Override
    public long getIdLong() {
        return user.getIdLong();
    }

    @Nonnull
    @Override
    public String getAsMention() {
        return "<@" + user.getId() + '>';
    }

    @Override
    public synchronized MemberImpl setPending(boolean pending) {
        if (pending) {
            this.meta |= PENDING_BIT;
        } else {
            this.meta &= ~PENDING_BIT;
        }
        return this;
    }

    @Nonnull
    @Override
    public String getDefaultAvatarId() {
        return user.getDefaultAvatarId();
    }

    @Override
    public synchronized MemberImpl setJoinDate(long joinDate) {
        this.meta = (this.meta & ~JOIN_DATE_MASK) | (Math.clamp(joinDate, 0L, MAX_JOIN_DATE) << JOIN_DATE_SHIFT);
        return this;
    }

    @Nullable
    @Override
    public DefaultGuildChannelUnion getDefaultChannel() {
        GuildImpl g = getGuild();
        DefaultGuildChannelUnion[] best = new DefaultGuildChannelUnion[1];
        g.getTextChannelCache().forEachUnordered(c -> {
            if ((best[0] == null || c.compareTo(best[0]) < 0) && hasPermission(c, Permission.VIEW_CHANNEL)) {
                best[0] = (DefaultGuildChannelUnion) c;
            }
        });
        g.getNewsChannelCache().forEachUnordered(c -> {
            if ((best[0] == null || c.compareTo(best[0]) < 0) && hasPermission(c, Permission.VIEW_CHANNEL)) {
                best[0] = (DefaultGuildChannelUnion) c;
            }
        });
        return best[0];
    }

    @Override
    public MemberImpl setBoostDate(long boostDate) {
        MemberExtras e = extras();
        if (e == null) {
            if (boostDate == 0) {
                return this;
            }
        } else if (e.boostDate == boostDate) {
            return this;
        }
        synchronized (this) {
            updateExtras(
                    getNicknameLocked(), getAvatarIdLocked(), getBannerIdLocked(), boostDate, getTimeOutEndLocked());
        }
        return this;
    }

    @Override
    public synchronized MemberImpl setFlags(int flags) {
        long inline = flags & INLINE_FLAGS_MASK;
        this.meta = (this.meta & ~((long) INLINE_FLAGS_MASK << FLAGS_SHIFT)) | (inline << FLAGS_SHIFT);
        // Discord currently uses 11 bits, this keeps potential future flags intact without growing every member
        int overflowFlags = flags & FLAGS_MASK & ~INLINE_FLAGS_MASK;
        MemberExtras e = extras();
        if (overflowFlags != (e != null ? e.overflowFlags : 0)) {
            updateExtras(
                    getNicknameLocked(),
                    getAvatarIdLocked(),
                    getBannerIdLocked(),
                    getBoostDateLocked(),
                    getTimeOutEndLocked(),
                    overflowFlags);
        }
        return this;
    }

    public boolean removeRole(long roleId) {
        if (!hasRole(roleId)) {
            return false;
        }
        synchronized (this) {
            Role[] cur = roles();
            if (cur == null || cur.length == 0) {
                return false;
            }
            int idx = -1;
            for (int i = 0, len = cur.length; i < len; i++) {
                if (cur[i].getIdLong() == roleId) {
                    idx = i;
                    break;
                }
            }
            if (idx < 0) {
                return false;
            }
            if (cur.length == 1) {
                updateRoles(null);
                return true;
            }
            Role[] next = new Role[cur.length - 1];
            if (idx > 0) {
                System.arraycopy(cur, 0, next, 0, idx);
            }
            int tail = cur.length - idx - 1;
            if (tail > 0) {
                System.arraycopy(cur, idx + 1, next, idx, tail);
            }
            Role[] interned = getGuild().internRoles(next);
            updateRoles(interned != null ? interned : next);
            return true;
        }
    }

    public long getBoostDateRaw() {
        MemberExtras e = extras();
        return e != null ? e.boostDate : 0L;
    }

    public long getTimeOutEndRaw() {
        MemberExtras e = extras();
        return e != null ? e.timeOutEnd : 0L;
    }

    @Override
    public boolean equals(Object o) {
        if (o == this) {
            return true;
        }
        if (!(o instanceof MemberImpl)) {
            return false;
        }

        MemberImpl oMember = (MemberImpl) o;
        return oMember.user.getIdLong() == user.getIdLong() && oMember.guild.getIdLong() == guild.getIdLong();
    }

    @Override
    public int hashCode() {
        int result = 31 + Long.hashCode(guild.getIdLong());
        return 31 * result + Long.hashCode(user.getIdLong());
    }

    @Override
    public String toString() {
        return new EntityString(this)
                .setName(getEffectiveName())
                .addMetadata("user", getUser())
                .addMetadata("guild", getGuild())
                .toString();
    }

    private static final class MemberExtras {
        final Role[] roles;
        final String nickname;
        final String avatarId;
        final String bannerId;
        final long boostDate;
        final long timeOutEnd;
        final int overflowFlags;

        MemberExtras(
                Role[] roles,
                String nickname,
                String avatarId,
                String bannerId,
                long boostDate,
                long timeOutEnd,
                int overflowFlags) {
            this.roles = roles;
            this.nickname = nickname;
            this.avatarId = avatarId;
            this.bannerId = bannerId;
            this.boostDate = boostDate;
            this.timeOutEnd = timeOutEnd;
            this.overflowFlags = overflowFlags;
        }
    }

    private static final class ImmutableRoleList extends AbstractList<Role> implements RandomAccess {
        private final Role[] roles;

        ImmutableRoleList(Role[] roles) {
            this.roles = roles;
        }

        @Override
        public Role get(int index) {
            return roles[index];
        }

        @Override
        public int size() {
            return roles.length;
        }

        @Override
        public boolean contains(Object o) {
            return indexOf(o) >= 0;
        }

        @Override
        public int indexOf(Object o) {
            if (o instanceof Role role) {
                Role[] arr = this.roles;
                for (int i = 0; i < arr.length; i++) {
                    if (role.equals(arr[i])) {
                        return i;
                    }
                }
            }
            return -1;
        }

        @Override
        public Object[] toArray() {
            return Arrays.copyOf(roles, roles.length, Object[].class);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T[] toArray(@Nonnull T[] a) {
            int size = roles.length;
            if (a.length < size) {
                return (T[]) Arrays.copyOf(roles, size, a.getClass());
            }
            System.arraycopy(roles, 0, a, 0, size);
            if (a.length > size) {
                a[size] = null;
            }
            return a;
        }

        @Override
        public void forEach(java.util.function.Consumer<? super Role> action) {
            Objects.requireNonNull(action);
            for (Role role : roles) {
                action.accept(role);
            }
        }

        @Nonnull
        @Override
        public Iterator<Role> iterator() {
            return new RoleIterator(roles);
        }

        @Override
        public Spliterator<Role> spliterator() {
            return Spliterators.spliterator(roles, Spliterator.ORDERED | Spliterator.IMMUTABLE | Spliterator.NONNULL);
        }
    }

    private static final class RoleIterator implements Iterator<Role> {
        private final Role[] roles;
        private int index;

        RoleIterator(Role[] roles) {
            this.roles = roles;
        }

        @Override
        public boolean hasNext() {
            return index < roles.length;
        }

        @Override
        public Role next() {
            int i = index;
            if (i >= roles.length) {
                throw new NoSuchElementException();
            }
            index = i + 1;
            return roles[i];
        }
    }
}
