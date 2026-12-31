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

package net.dv8tion.jda.internal.utils;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.*;
import net.dv8tion.jda.api.entities.channel.attribute.ICategorizableChannel;
import net.dv8tion.jda.api.entities.channel.attribute.IPermissionContainer;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.entities.emoji.RichCustomEmoji;
import net.dv8tion.jda.api.exceptions.DetachedEntityException;
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException;
import net.dv8tion.jda.internal.entities.MemberImpl;
import net.dv8tion.jda.internal.entities.channel.mixin.attribute.IInteractionPermissionMixin;
import net.dv8tion.jda.internal.entities.channel.mixin.attribute.IPermissionContainerMixin;
import net.dv8tion.jda.internal.interactions.ChannelInteractionPermissions;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class PermissionUtil {
    private static final long ALL_PERMISSIONS = Permission.getRaw(Permission.values());
    private static final long ALL_CHANNEL_PERMISSIONS = Permission.getRaw(
            Arrays.stream(Permission.values()).filter(Permission::isChannel).toList());

    /**
     * Checks if one given Member can interact with a 2nd given Member - in a
     * permission sense (kick/ban/modify perms).
     * This only checks the Role-Position and does not check the actual permission
     * (kick/ban/manage_role/...)
     *
     * @param issuer
     *               The member that tries to interact with 2nd member
     * @param target
     *               The member that is the target of the interaction
     *
     * @throws IllegalArgumentException
     *                                  if any of the provided parameters is
     *                                  {@code null}
     *                                  or the provided entities are not from the
     *                                  same guild
     *
     * @return True, if issuer can interact with target in guild
     */
    public static boolean canInteract(Member issuer, Member target) {
        Checks.notNull(issuer, "Issuer Member");
        Checks.notNull(target, "Target Member");

        Guild guild = issuer.getGuild();
        if (!guild.equals(target.getGuild())) {
            throw new IllegalArgumentException("Provided members must both be Member objects of the same Guild!");
        }
        if (issuer.isOwner()) {
            return true;
        }
        if (target.isOwner()) {
            return false;
        }
        Role issuerHighest = getHighestRole(issuer);
        Role targetHighest = getHighestRole(target);
        return issuerHighest != null && (targetHighest == null || canInteract(issuerHighest, targetHighest));
    }

    private static Role getHighestRole(Member member) {
        if (member instanceof MemberImpl memberImpl) {
            Role[] roles = memberImpl.getSortedRolesArray();
            return roles.length == 0 ? null : roles[0];
        }
        List<Role> roles = member.getRoles();
        return roles.isEmpty() ? null : roles.getFirst();
    }

    /**
     * Checks if a given Member can interact with a given Role - in a permission
     * sense (kick/ban/modify perms).
     * This only checks the Role-Position and does not check the actual permission
     * (kick/ban/manage_role/...)
     *
     * @param issuer
     *               The member that tries to interact with the role
     * @param target
     *               The role that is the target of the interaction
     *
     * @throws IllegalArgumentException
     *                                  if any of the provided parameters is
     *                                  {@code null}
     *                                  or the provided entities are not from the
     *                                  same guild
     *
     * @return True, if issuer can interact with target
     */
    public static boolean canInteract(Member issuer, Role target) {
        Checks.notNull(issuer, "Issuer Member");
        Checks.notNull(target, "Target Role");

        Guild guild = issuer.getGuild();
        if (!guild.equals(target.getGuild())) {
            throw new IllegalArgumentException("Provided Member issuer and Role target must be from the same Guild!");
        }
        if (issuer.isOwner()) {
            return true;
        }
        Role issuerHighest = getHighestRole(issuer);
        return issuerHighest != null && canInteract(issuerHighest, target);
    }

    /**
     * Checks if one given Role can interact with a 2nd given Role - in a permission
     * sense (kick/ban/modify perms).
     * This only checks the Role-Position and does not check the actual permission
     * (kick/ban/manage_role/...)
     *
     * @param issuer
     *               The role that tries to interact with 2nd role
     * @param target
     *               The role that is the target of the interaction
     *
     * @throws IllegalArgumentException
     *                                  if any of the provided parameters is
     *                                  {@code null}
     *                                  or the provided entities are not from the
     *                                  same guild
     *
     * @return True, if issuer can interact with target
     */
    public static boolean canInteract(Role issuer, Role target) {
        Checks.notNull(issuer, "Issuer Role");
        Checks.notNull(target, "Target Role");

        if (!issuer.getGuild().equals(target.getGuild())) {
            throw new IllegalArgumentException("The 2 Roles are not from same Guild!");
        }
        return target.compareTo(issuer) < 0;
    }

    /**
     * Check whether the provided {@link Member}
     * can use the specified {@link RichCustomEmoji Emoji}.
     *
     * <p>
     * If the specified Member is not in the emoji's guild or the emoji provided is
     * from a message this will return false.
     * Otherwise, it will check if the emoji is restricted to any roles and if that
     * is the case if the Member has one of these.
     *
     * <br>
     * <b>Note</b>: This is not checking if the issuer owns the Guild or not.
     *
     * @param issuer
     *               The member that tries to interact with the Emoji
     * @param emoji
     *               The emoji that is the target interaction
     *
     * @throws IllegalArgumentException
     *                                  if any of the provided parameters is
     *                                  {@code null}
     *                                  or the provided entities are not from the
     *                                  same guild
     *
     * @return True, if the issuer can interact with the emoji
     */
    public static boolean canInteract(Member issuer, RichCustomEmoji emoji) {
        Checks.notNull(issuer, "Issuer Member");
        Checks.notNull(emoji, "Target Emoji");

        if (!issuer.getGuild().equals(emoji.getGuild())) {
            throw new IllegalArgumentException("The issuer and target are not in the same Guild");
        }

        Set<Role> emojiRoles = emoji.getRoles();
        if (emojiRoles.isEmpty()) {
            return true; // emoji unrestricted
        }
        if (issuer instanceof MemberImpl memberImpl) {
            return memberImpl.hasAnyRole(emojiRoles);
        }
        return !Collections.disjoint(issuer.getRoles(), emojiRoles);
    }

    /**
     * Checks whether the specified {@link RichCustomEmoji Emoji} can be used by the
     * provided
     * {@link User} in the {@link MessageChannel
     * MessageChannel}.
     *
     * @param issuer
     *                    The user that tries to interact with the emoji
     * @param emoji
     *                    The emoji that is the target interaction
     * @param channel
     *                    The MessageChannel this emoji should be interacted within
     * @param botOverride
     *                    Whether bots can use non-managed emojis in other guilds
     *
     * @throws IllegalArgumentException
     *                                  if any of the provided parameters is
     *                                  {@code null}
     *                                  or the provided entities are not from the
     *                                  same guild
     *
     * @return True, if the issuer can interact with the emoji within the specified
     *         MessageChannel
     */
    public static boolean canInteract(User issuer, RichCustomEmoji emoji, MessageChannel channel, boolean botOverride) {
        Checks.notNull(issuer, "Issuer Member");
        Checks.notNull(emoji, "Target Emoji");
        Checks.notNull(channel, "Target Channel");

        if (emoji.getGuild() == null || !emoji.getGuild().isMember(issuer)) {
            return false; // cannot use an emoji if you're not in its guild
        }
        Member member = emoji.getGuild().getMemberById(issuer.getIdLong());
        if (!canInteract(member, emoji)) {
            return false;
        }
        // external means it is available outside of its own guild - works for bots or
        // if its
        // managed
        // currently we cannot check whether other users have nitro, we assume no here
        boolean external = emoji.isManaged() || (issuer.isBot() && botOverride);
        switch (channel.getType()) {
            case TEXT:
                TextChannel text = (TextChannel) channel;
                member = text.getGuild().getMemberById(issuer.getIdLong());
                return emoji.getGuild().equals(text.getGuild()) // within the same guild
                        || (external
                                && member != null
                                && member.hasPermission(text, Permission.MESSAGE_EXT_EMOJI)); // in different guild
            default:
                return external; // In Group or Private it only needs to be external
        }
    }

    /**
     * Checks whether the specified {@link RichCustomEmoji} can be used by the
     * provided
     * {@link User} in the {@link MessageChannel
     * MessageChannel}.
     *
     * @param issuer
     *                The user that tries to interact with the emoji
     * @param emoji
     *                The emoji that is the target interaction
     * @param channel
     *                The MessageChannel this emoji should be interacted within
     *
     * @throws IllegalArgumentException
     *                                  if any of the provided parameters is
     *                                  {@code null}
     *                                  or the provided entities are not from the
     *                                  same guild
     *
     * @return True, if the issuer can interact with the emoji within the specified
     *         MessageChannel
     */
    public static boolean canInteract(User issuer, RichCustomEmoji emoji, MessageChannel channel) {
        return canInteract(issuer, emoji, channel, true);
    }

    /**
     * Checks to see if the {@link Member} has
     * the specified {@link Permission Permissions}
     * in the specified {@link Guild}. This
     * method properly deals with Owner status.
     *
     * <p>
     * <b>Note:</b> this is based on effective permissions, not literal permissions.
     * If a member has permissions that would
     * enable them to do something without the literal permission to do it, this
     * will still return true.
     * <br>
     * Example: If a member has the
     * {@link Permission#ADMINISTRATOR} permission, they will be
     * able to
     * {@link Permission#MANAGE_SERVER} as well, even without
     * the literal permissions.
     *
     * @param member
     *                    The {@link Member}
     *                    whose permissions are being checked.
     * @param permissions
     *                    The {@link Permission Permissions}
     *                    being checked for.
     *
     * @throws IllegalArgumentException
     *                                  if any of the provided parameters is null
     *
     * @return True -
     *         if the {@link Member} effectively
     *         has the specified {@link Permission Permissions}.
     */
    public static boolean checkPermission(Member member, Permission... permissions) {
        Checks.notNull(member, "Member");
        Checks.notNull(permissions, "Permissions");

        long effectivePerms = getEffectivePermission(member);
        return isApplied(effectivePerms, Permission.ADMINISTRATOR.getRawValue())
                || isApplied(effectivePerms, Permission.getRaw(permissions));
    }

    /**
     * Checks to see if the {@link Member} has the specified {@link Permission Permissions}
     * in the specified {@link GuildChannel}. This method properly deals with
     * {@link PermissionOverride PermissionOverrides} and Owner status.
     *
     * <p><b>Note:</b> this is based on effective permissions, not literal permissions. If a member has permissions that would
     * enable them to do something without the literal permission to do it, this will still return true.
     * <br>Example: If a member has the {@link Permission#ADMINISTRATOR} permission, they will be able to
     * {@link Permission#MESSAGE_SEND} in every channel.
     *
     * @param  channel
     *         The {@link GuildChannel} being checked.
     * @param  member
     *         The {@link Member} whose permissions are being checked.
     * @param  permissions
     *         The {@link Permission Permissions} being checked for.
     *
     * @throws IllegalArgumentException
     *         if any of the provided parameters is {@code null}
     *         or the provided entities are not from the same guild
     *
     * @return True -
     *         if the {@link Member} effectively has the specified {@link Permission Permissions}.
     */
    public static boolean checkPermission(GuildChannel channel, Member member, Permission... permissions) {
        if (isInteractionPermissionOverride(channel)) {
            IInteractionPermissionMixin<?> mixin = (IInteractionPermissionMixin<?>) channel;
            long interactionPermissions = getInteractionPermissions(mixin, member);
            long rawPermissions = Permission.getRaw(permissions);
            return (interactionPermissions & rawPermissions) == rawPermissions;
        }

        return checkPermission(channel.getPermissionContainer(), member, permissions);
    }

    private static boolean checkPermission(IPermissionContainer channel, Member member, Permission... permissions) {
        Checks.notNull(channel, "Channel");
        Checks.notNull(member, "Member");
        Checks.notNull(permissions, "Permissions");

        checkGuild(channel.getGuild(), member.getGuild(), "Member");

        long rawPerms = Permission.getRaw(permissions);
        long effectivePerms = getEffectivePermission(channel, member, rawPerms);
        return isApplied(effectivePerms, rawPerms);
    }

    /**
     * Checks if the member has any of the specified permissions. Also checks for
     * owners and administrators.
     *
     * @param member
     *                    The member whose permissions are being checked
     * @param permissions
     *                    The permissions being checked for
     *
     * @throws IllegalArgumentException
     *                                         If any of the provided parameters are
     *                                         null, or no permissions were given
     * @throws InsufficientPermissionException
     *                                         If the member has none of the
     *                                         specified permissions
     */
    public static void requireAnyPermission(Member member, Permission... permissions) {
        Checks.notNull(member, "Member");
        Checks.notEmpty(permissions, "Permissions");

        long effective = getEffectivePermission(member);
        if (isApplied(effective, Permission.ADMINISTRATOR.getRawValue())) {
            return;
        }
        for (Permission permission : permissions) {
            if (isApplied(effective, permission.getRawValue())) {
                return;
            }
        }

        String reason = Stream.of(permissions).map(Permission::name).collect(Collectors.joining(" or "));
        throw new InsufficientPermissionException(
                member.getGuild(), permissions[0], "You need the " + reason + " permission to perform this action!");
    }

    /**
     * Gets the {@code long} representation of the effective permissions allowed for
     * this {@link Member}
     * in this {@link Guild}. This can be used in
     * conjunction with
     * {@link Permission#getPermissions(long)
     * Permission.getPermissions(int)} to easily get a list of all
     * {@link Permission Permissions} that this member has in
     * this {@link Guild}.
     *
     * <p>
     * <b>This only returns the Guild-level permissions!</b>
     *
     * @param member
     *               The {@link Member} whose
     *               permissions are being checked.
     *
     * @throws IllegalArgumentException
     *                                  if any of the provided parameters is
     *                                  {@code null}
     *                                  or the provided entities are not from the
     *                                  same guild
     * @throws DetachedEntityException
     *                                  If the provided member is in a guild the bot
     *                                  is not a member of
     *
     * @return The {@code long} representation of the literal permissions that
     *         this {@link Member} has in this
     *         {@link Guild}.
     */
    public static long getEffectivePermission(Member member) {
        Checks.notNull(member, "Member");

        if (member.isDetached()) {
            throw new DetachedEntityException(
                    "Cannot get the effective permissions of a detached member without a channel. "
                            + "Instead, please use the Member methods while supplying a GuildChannel");
        }

        if (member.isOwner()) {
            return ALL_PERMISSIONS;
        }
        // Default to binary OR of all global permissions in this guild
        long permission = member.getGuild().getPublicRole().getPermissionsRaw();
        if (member instanceof MemberImpl memberImpl) {
            for (Role role : memberImpl.getRolesArray()) {
                permission |= role.getPermissionsRaw();
                if (isApplied(permission, Permission.ADMINISTRATOR.getRawValue())) {
                    return ALL_PERMISSIONS;
                }
            }
        } else {
            for (Role role : member.getUnsortedRoles()) {
                permission |= role.getPermissionsRaw();
                if (isApplied(permission, Permission.ADMINISTRATOR.getRawValue())) {
                    return ALL_PERMISSIONS;
                }
            }
        }
        // See
        // https://discord.com/developers/docs/topics/permissions#permissions-for-timed-out-members
        if (member.isTimedOut()) {
            permission &= Permission.VIEW_CHANNEL.getRawValue() | Permission.MESSAGE_HISTORY.getRawValue();
        }
        return permission;
    }

    /**
     * Gets the {@code long} representation of the effective permissions allowed for
     * this {@link Member}
     * in this {@link IPermissionContainer GuildChannel}. This can be used in
     * conjunction with
     * {@link Permission#getPermissions(long)
     * Permission.getPermissions(long)} to easily get a list of all
     * {@link Permission Permissions} that this member can use
     * in this {@link IPermissionContainer GuildChannel}.
     * <br>
     * This functions very similarly to how
     * {@link Role#getPermissionsRaw()
     * Role.getPermissionsRaw()}.
     *
     * <p><b>Note:</b> For members connected to a voice channel but which had their access revoked,
     * {@link Permission#VOICE_SET_STATUS} will not be included if {@link net.dv8tion.jda.api.utils.cache.CacheFlag#VOICE_STATE CacheFlag.VOICE_STATE} is not enabled. (except for {@linkplain Guild#getSelfMember() self-members})
     *
     * @param channel
     *                The {@link IPermissionContainer GuildChannel} being checked.
     * @param member
     *                The {@link Member} whose
     *                permissions are being checked.
     *
     * @throws IllegalArgumentException
     *                                  if any of the provided parameters is
     *                                  {@code null}
     *                                  or the provided entities are not from the
     *                                  same guild
     * @throws DetachedEntityException
     *                                  If the provided member is in a guild the bot
     *                                  is not a member of
     *
     * @return The {@code long} representation of the effective permissions that
     *         this {@link Member}
     *         has in this {@link IPermissionContainer GuildChannel}.
     */
    public static long getEffectivePermission(GuildChannel channel, Member member) {
        return getEffectivePermission(channel, member, ALL_PERMISSIONS);
    }

    private static long getEffectivePermission(GuildChannel channel, Member member, long requiredPerms) {
        Checks.notNull(channel, "Channel");
        Checks.notNull(member, "Member");

        if (isInteractionPermissionOverride(channel)) {
            return getInteractionPermissions(((IInteractionPermissionMixin<?>) channel), member);
        }

        if (isInheritingPermissionsFromContainer(channel)) {
            return getEffectivePermission(channel.getPermissionContainer(), member, requiredPerms);
        }

        Checks.check(
                channel.getGuild().equals(member.getGuild()),
                "Provided channel and provided member are not of the same guild!");

        if (member.isDetached()) {
            throw new DetachedEntityException("Cannot get the effective permissions of a detached member. "
                    + "Instead, please use the Member methods while supplying a GuildChannel");
        }

        if (member.isOwner()) {
            // Owner effectively has all permissions
            return ALL_PERMISSIONS;
        }

        long permission = getEffectivePermission(member);
        long admin = Permission.ADMINISTRATOR.getRawValue();
        if (isApplied(permission, admin)) {
            return ALL_PERMISSIONS;
        }

        boolean timedOut = member.isTimedOut();
        long manageChannelBit = Permission.MANAGE_CHANNEL.getRawValue();
        // MANAGE_CHANNEL allows to delete channels within a category
        // (this is undocumented behavior); skip unless caller cares about MANAGE_CHANNEL and it isn't already set
        if (!timedOut
                && (requiredPerms & manageChannelBit) != 0L
                && !isApplied(permission, manageChannelBit)
                && channel instanceof ICategorizableChannel categorizableChannel) {
            net.dv8tion.jda.api.entities.channel.concrete.Category parentCategory =
                    categorizableChannel.getParentCategory();
            if (parentCategory != null
                    && hasEffectivePermission(parentCategory, member, permission, Permission.MANAGE_CHANNEL)) {
                permission |= manageChannelBit;
            }
        }

        permission = applyExplicitOverrides(channel, member, permission);
        long viewChannel = Permission.VIEW_CHANNEL.getRawValue();
        long connectChannel = Permission.VOICE_CONNECT.getRawValue();

        // When the permission to view the channel or to connect to the channel is not
        // applied it is
        // not granted
        // This means that we have no access to this channel at all
        // See https://github.com/discord/discord-api-docs/issues/1522
        boolean hasConnect = !channel.getType().isAudio() || isApplied(permission, connectChannel);
        boolean hasAccess = isApplied(permission, viewChannel) && hasConnect;

        // See
        // https://discord.com/developers/docs/topics/permissions#permissions-for-timed-out-members
        if (timedOut) {
            permission &= viewChannel | Permission.MESSAGE_HISTORY.getRawValue();
        }

        if (hasAccess) {
            return permission;
        } else {
            // https://docs.discord.com/developers/topics/permissions#implicit-permissions
            long implicitPermissions = 0;

            // One exception is SET_VOICE_CHANNEL_STATUS: a user who is already connected to a voice channel
            // can still set its status without the CONNECT permission.
            GuildVoiceState voiceState = member.getVoiceState();
            if (voiceState != null && channel.equals(voiceState.getChannel())) {
                implicitPermissions |= Permission.VOICE_SET_STATUS.getRawValue();
            }

            // Return only implicit permissions the member would have had.
            return permission & implicitPermissions;
        }
    }

    /**
     * Gets the {@code long} representation of the effective permissions allowed for
     * this {@link Role}
     * in this {@link IPermissionContainer GuildChannel}. This can be used in
     * conjunction with
     * {@link Permission#getPermissions(long)
     * Permission.getPermissions(long)} to easily get a list of all
     * {@link Permission Permissions} that this role can use in
     * this {@link IPermissionContainer GuildChannel}.
     *
     * @param channel
     *                The {@link IPermissionContainer GuildChannel} in which
     *                permissions are being checked.
     * @param role
     *                The {@link Role} whose
     *                permissions are being checked.
     *
     * @throws IllegalArgumentException
     *                                  if any of the provided parameters is
     *                                  {@code null}
     *                                  or the provided entities are not from the
     *                                  same guild
     *
     * @return The {@code long} representation of the effective permissions that
     *         this {@link Role}
     *         has in this {@link IPermissionContainer GuildChannel}
     */
    public static long getEffectivePermission(GuildChannel channel, Role role) {
        Checks.notNull(channel, "Channel");
        Checks.notNull(role, "Role");
        checkGuild(channel.getGuild(), role.getGuild(), "Role");

        if (channel.isDetached()) {
            return 0L;
        }

        if (isInheritingPermissionsFromContainer(channel)) {
            return getEffectivePermission(channel.getPermissionContainer(), role);
        }

        long permissions = getExplicitPermission(channel, role);
        if (isApplied(permissions, Permission.ADMINISTRATOR.getRawValue())) {
            return ALL_CHANNEL_PERMISSIONS;
        } else if (!isApplied(permissions, Permission.VIEW_CHANNEL.getRawValue())) {
            return 0;
        }
        return permissions;
    }

    /**
     * Retrieves the explicit permissions of the specified
     * {@link Member}
     * in its hosting {@link Guild}.
     * <br>
     * This method does not calculate the owner in.
     *
     * <p>
     * All permissions returned are explicitly granted to this Member via its
     * {@link Role Roles}.
     * <br>
     * Permissions like {@link Permission#ADMINISTRATOR
     * Permission.ADMINISTRATOR} do not
     * grant other permissions in this value.
     *
     * @param member
     *               The non-null {@link Member}
     *               for which to get implicit permissions
     *
     * @throws IllegalArgumentException
     *                                  If the specified member is {@code null}
     * @throws DetachedEntityException
     *                                  If the provided member is in a guild the bot
     *                                  is not a member of
     *
     * @return Primitive (unsigned) long value with the implicit permissions of the
     *         specified member
     */
    public static long getExplicitPermission(Member member) {
        Checks.notNull(member, "Member");

        if (member.isDetached()) {
            throw new DetachedEntityException(
                    "Cannot get the explicit permissions of a detached member without a channel. "
                            + "Instead, please use the Member methods while supplying a GuildChannel");
        }

        Guild guild = member.getGuild();
        long permission = guild.getPublicRole().getPermissionsRaw();

        if (member instanceof MemberImpl memberImpl) {
            for (Role role : memberImpl.getRolesArray()) {
                permission |= role.getPermissionsRaw();
            }
        } else {
            for (Role role : member.getUnsortedRoles()) {
                permission |= role.getPermissionsRaw();
            }
        }

        return permission;
    }

    /**
     * Retrieves the explicit permissions of the specified
     * {@link Member}
     * in its hosting {@link Guild} and specific
     * {@link IPermissionContainer GuildChannel}.
     * <br>
     * This method does not calculate the owner in.
     * <b>Allowed permissions override denied permissions of
     * {@link PermissionOverride
     * PermissionOverrides}!</b>
     *
     * <p>
     * All permissions returned are explicitly granted to this Member via its
     * {@link Role Roles}.
     * <br>
     * Permissions like {@link Permission#ADMINISTRATOR
     * Permission.ADMINISTRATOR} do not
     * grant other permissions in this value.
     * <p>
     * This factor in all {@link PermissionOverride
     * PermissionOverrides} that affect this member
     * and only grants the ones that are explicitly given.
     *
     * @param channel
     *                The target channel of which to check
     *                {@link PermissionOverride
     *                PermissionOverrides}
     * @param member
     *                The non-null {@link Member
     *                Member} for which to get implicit permissions
     *
     * @throws IllegalArgumentException
     *                                  If any of the arguments is {@code null}
     *                                  or the specified entities are not from the
     *                                  same
     *                                  {@link Guild
     *                                  Guild}
     *
     * @return Primitive (unsigned) long value with the implicit permissions of the
     *         specified member in the specified channel
     */
    public static long getExplicitPermission(GuildChannel channel, Member member) {
        return getExplicitPermission(channel, member, true);
    }

    /**
     * Retrieves the explicit permissions of the specified
     * {@link Member}
     * in its hosting {@link Guild} and specific
     * {@link IPermissionContainer GuildChannel}.
     * <br>
     * This method does not calculate the owner in.
     * <b>Allowed permissions override denied permissions of
     * {@link PermissionOverride
     * PermissionOverrides}!</b>
     *
     * <p>
     * All permissions returned are explicitly granted to this Member via its
     * {@link Role Roles}.
     * <br>
     * Permissions like {@link Permission#ADMINISTRATOR
     * Permission.ADMINISTRATOR} do not
     * grant other permissions in this value.
     * <p>
     * This factor in all {@link PermissionOverride
     * PermissionOverrides} that affect this member
     * and only grants the ones that are explicitly given.
     *
     * @param channel
     *                     The target channel of which to check
     *                     {@link PermissionOverride
     *                     PermissionOverrides}
     * @param member
     *                     The non-null {@link Member
     *                     Member} for which to get implicit permissions
     * @param includeRoles
     *                     Whether the base role permissions should be included
     *
     * @throws IllegalArgumentException
     *                                  If any of the arguments is {@code null}
     *                                  or the specified entities are not from the
     *                                  same
     *                                  {@link Guild
     *                                  Guild}
     * @throws DetachedEntityException
     *                                  If the provided member is in a guild the bot
     *                                  is not a member of
     *
     * @return Primitive (unsigned) long value with the implicit permissions of the
     *         specified member in the specified channel
     */
    public static long getExplicitPermission(GuildChannel channel, Member member, boolean includeRoles) {
        Checks.notNull(channel, "Channel");
        Checks.notNull(member, "Member");

        checkGuild(channel.getGuild(), member.getGuild(), "Member");

        if (member.isDetached()) {
            throw new DetachedEntityException("Cannot get the explicit permissions of a detached member. "
                    + "Instead, please use the Member methods while supplying a GuildChannel");
        }

        if (isInteractionPermissionOverride(channel)) {
            return getInteractionPermissions((IInteractionPermissionMixin<?>) channel, member);
        }

        long permission = includeRoles ? getExplicitPermission(member) : 0L;

        return applyExplicitOverrides(channel, member, permission);
    }

    /**
     * Retrieves the explicit permissions of the specified
     * {@link Role}
     * in its hosting {@link Guild} and specific
     * {@link IPermissionContainer GuildChannel}.
     * <br>
     * <b>Allowed permissions override denied permissions of
     * {@link PermissionOverride
     * PermissionOverrides}!</b>
     *
     * <p>
     * All permissions returned are explicitly granted to this Role.
     * <br>
     * Permissions like {@link Permission#ADMINISTRATOR
     * Permission.ADMINISTRATOR} do not
     * grant other permissions in this value.
     * <p>
     * This factor in existing
     * {@link PermissionOverride PermissionOverrides}
     * if possible.
     *
     * @param channel
     *                The target channel of which to check
     *                {@link PermissionOverride
     *                PermissionOverrides}
     * @param role
     *                The non-null {@link Role}
     *                for which to get implicit permissions
     *
     * @throws IllegalArgumentException
     *                                  If any of the arguments is {@code null}
     *                                  or the specified entities are not from the
     *                                  same
     *                                  {@link Guild
     *                                  Guild}
     *
     * @return Primitive (unsigned) long value with the implicit permissions of the
     *         specified role in the specified channel
     */
    public static long getExplicitPermission(GuildChannel channel, Role role) {
        return getExplicitPermission(channel, role, true);
    }

    /**
     * Retrieves the explicit permissions of the specified
     * {@link Role}
     * in its hosting {@link Guild} and specific
     * {@link IPermissionContainer GuildChannel}.
     * <br>
     * <b>Allowed permissions override denied permissions of
     * {@link PermissionOverride
     * PermissionOverrides}!</b>
     *
     * <p>
     * All permissions returned are explicitly granted to this Role.
     * <br>
     * Permissions like {@link Permission#ADMINISTRATOR
     * Permission.ADMINISTRATOR} do not
     * grant other permissions in this value.
     * <p>
     * This factor in existing
     * {@link PermissionOverride PermissionOverrides}
     * if possible.
     *
     * @param channel
     *                     The target channel of which to check
     *                     {@link PermissionOverride
     *                     PermissionOverrides}
     * @param role
     *                     The non-null {@link Role
     *                     Role} for which to get implicit permissions
     * @param includeRoles
     *                     Whether the base role permissions should be included
     *
     * @throws IllegalArgumentException
     *                                  If any of the arguments is {@code null}
     *                                  or the specified entities are not from the
     *                                  same
     *                                  {@link Guild
     *                                  Guild}
     * @throws DetachedEntityException
     *                                  If the provided role is in a guild the bot
     *                                  is not a member of
     *
     * @return Primitive (unsigned) long value with the implicit permissions of the
     *         specified role in the specified channel
     */
    public static long getExplicitPermission(GuildChannel channel, Role role, boolean includeRoles) {
        Checks.notNull(channel, "Channel");
        Checks.notNull(role, "Role");

        // Can't know exactly what the role's permissions in that channel are, since we
        // don't have
        // the overrides.
        if (role.isDetached()) {
            throw new DetachedEntityException("Cannot get the explicit permissions of a detached role");
        }

        checkGuild(channel.getGuild(), role.getGuild(), "Role");

        if (channel.isDetached()) {
            return 0L;
        }

        IPermissionContainer permsChannel = channel.getPermissionContainer();

        Guild guild = role.getGuild();

        long permission =
                includeRoles ? role.getPermissionsRaw() | guild.getPublicRole().getPermissionsRaw() : 0;
        PermissionOverride override = permsChannel.getPermissionOverride(guild.getPublicRole());
        if (override != null) {
            permission = apply(permission, override.getAllowedRaw(), override.getDeniedRaw());
        }
        if (role.isPublicRole()) {
            return permission;
        }

        override = permsChannel.getPermissionOverride(role);

        return override == null ? permission : apply(permission, override.getAllowedRaw(), override.getDeniedRaw());
    }

    @SuppressWarnings("ReferenceEquality")
    private static boolean isInheritingPermissionsFromContainer(GuildChannel channel) {
        // Intentionally checking reference equality to handle "return this;" implementation
        return channel.getPermissionContainer() != channel;
    }

    private static boolean isInteractionPermissionOverride(GuildChannel channel) {
        return channel instanceof IInteractionPermissionMixin<?>;
    }

    private static long getInteractionPermissions(IInteractionPermissionMixin<?> channel, Member member) {
        Checks.notNull(member, "Member");
        checkGuild(channel.getGuild(), member.getGuild(), "Member");

        if (member.isOwner()) {
            return ALL_PERMISSIONS;
        }

        ChannelInteractionPermissions interactionPermissions = channel.getInteractionPermissions();
        if (interactionPermissions.getMemberId() == member.getIdLong()) {
            return interactionPermissions.getPermissions();
        }

        if (channel.isObfuscated()) {
            if (member.getIdLong() == channel.getJDA().getSelfUser().getIdLong()) {
                // We know if the channel is obfuscated, the self-user has no permissions to see it
                return 0L;
            }

            throw new DetachedEntityException(Helpers.format(
                    "The requested member %s is not the interacting user (%s). "
                            + "Since the used channel is obfuscated the permissions of other members cannot be determined.",
                    member.getId(), Long.toUnsignedString(interactionPermissions.getMemberId())));
        }

        return 0L;
    }

    private static boolean hasEffectivePermission(
            IPermissionContainer channel, Member member, long guildEffectivePermission, Permission target) {
        long permission = applyExplicitOverrides(channel, member, guildEffectivePermission);
        long viewChannel = Permission.VIEW_CHANNEL.getRawValue();
        boolean hasAccess = isApplied(permission, viewChannel);
        if (!hasAccess) {
            return false;
        }
        if (member.isTimedOut()) {
            permission &= viewChannel | Permission.MESSAGE_HISTORY.getRawValue();
        }
        return isApplied(permission, target.getRawValue());
    }

    private static long applyExplicitOverrides(GuildChannel channel, Member member, long permission) {
        IPermissionContainer permsChannel = channel.getPermissionContainer();
        if (permsChannel instanceof IPermissionContainerMixin<?> mixin) {
            Long2ObjectMap<PermissionOverride> overrides = mixin.getPermissionOverrideMapReadOnly();
            if (overrides != null) {
                if (overrides.isEmpty()) {
                    return permission;
                }
                PermissionOverride override = overrides.get(member.getGuild().getIdLong());
                long allowRaw = 0;
                long denyRaw = 0;
                if (override != null) {
                    denyRaw = override.getDeniedRaw();
                    allowRaw = override.getAllowedRaw();
                }

                long allowRole = 0;
                long denyRole = 0;
                if (member instanceof MemberImpl memberImpl) {
                    for (Role role : memberImpl.getRolesArray()) {
                        override = overrides.get(role.getIdLong());
                        if (override != null) {
                            denyRole |= override.getDeniedRaw();
                            allowRole |= override.getAllowedRaw();
                        }
                    }
                } else {
                    for (Role role : member.getUnsortedRoles()) {
                        override = overrides.get(role.getIdLong());
                        if (override != null) {
                            denyRole |= override.getDeniedRaw();
                            allowRole |= override.getAllowedRaw();
                        }
                    }
                }
                allowRaw = (allowRaw & ~denyRole) | allowRole;
                denyRaw = (denyRaw & ~allowRole) | denyRole;

                override = overrides.get(member.getIdLong());
                if (override != null) {
                    long oDeny = override.getDeniedRaw();
                    long oAllow = override.getAllowedRaw();
                    allowRaw = (allowRaw & ~oDeny) | oAllow;
                    denyRaw = (denyRaw & ~oAllow) | oDeny;
                }
                return apply(permission, allowRaw, denyRaw);
            }
        }
        PermissionOverride override =
                permsChannel.getPermissionOverride(member.getGuild().getPublicRole());
        long allowRaw = 0;
        long denyRaw = 0;
        if (override != null) {
            denyRaw = override.getDeniedRaw();
            allowRaw = override.getAllowedRaw();
        }

        long allowRole = 0;
        long denyRole = 0;
        if (member instanceof MemberImpl memberImpl) {
            for (Role role : memberImpl.getRolesArray()) {
                override = permsChannel.getPermissionOverride(role);
                if (override != null) {
                    denyRole |= override.getDeniedRaw();
                    allowRole |= override.getAllowedRaw();
                }
            }
        } else {
            for (Role role : member.getUnsortedRoles()) {
                override = permsChannel.getPermissionOverride(role);
                if (override != null) {
                    // important to update role cascade not others
                    denyRole |= override.getDeniedRaw();
                    allowRole |= override.getAllowedRaw();
                }
            }
        }
        // Override the raw values of public role then apply role cascade
        allowRaw = (allowRaw & ~denyRole) | allowRole;
        denyRaw = (denyRaw & ~allowRole) | denyRole;

        override = permsChannel.getPermissionOverride(member);
        if (override != null) {
            // finally override the role cascade with member overrides
            long oDeny = override.getDeniedRaw();
            long oAllow = override.getAllowedRaw();
            allowRaw = (allowRaw & ~oDeny) | oAllow;
            denyRaw = (denyRaw & ~oAllow) | oDeny;
            // this time we need to exclude new allowed bits from old denied ones and OR the
            // new
            // denied bits as final overrides
        }
        return apply(permission, allowRaw, denyRaw);
    }

    /*
     * Check whether the specified permission is applied in the bits
     */
    private static boolean isApplied(long permissions, long perms) {
        return (permissions & perms) == perms;
    }

    private static long apply(long permission, long allow, long deny) {
        permission &= ~deny; // Deny everything that the cascade of roles denied.
        permission |= allow; // Allow all the things that the cascade of roles allowed
        // The allowed bits override the denied ones!
        return permission;
    }

    private static void checkGuild(Guild o1, Guild o2, String name) {
        Checks.check(
                o1.getIdLong() == o2.getIdLong(), "Specified %s is not in the same guild! (%s / %s)", name, o1, o2);
    }
}
