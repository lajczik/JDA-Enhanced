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

import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel;
import net.dv8tion.jda.api.requests.Route;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import net.dv8tion.jda.api.utils.MiscUtil;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.entities.channel.concrete.PrivateChannelImpl;
import net.dv8tion.jda.internal.requests.DeferredRestAction;
import net.dv8tion.jda.internal.requests.RestActionImpl;
import net.dv8tion.jda.internal.utils.EntityString;
import net.dv8tion.jda.internal.utils.Helpers;

import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.FormattableFlags;
import java.util.Formatter;
import java.util.HexFormat;
import java.util.List;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

public class UserImpl extends UserSnowflakeImpl implements User {
    private static final int BOT_BIT = 1 << 31;
    private static final int SYSTEM_BIT = 1 << 30;
    private static final int PUBLIC_FLAGS_MASK = ~(BOT_BIT | SYSTEM_BIT);

    protected final JDAImpl api;

    private static final byte AVATAR_NONE = 0;
    private static final byte AVATAR_STATIC = 1;
    private static final byte AVATAR_ANIMATED = 2;
    private static final byte AVATAR_RAW = 3;

    protected short discriminator;
    // The avatar hash is 128-bit hex with an optional "a_" prefix. Storing the bits instead of a string saves
    // about 60 bytes for each user. Guarded by the monitor of this instance.
    private byte avatarType = AVATAR_NONE;
    private long avatarHigh;
    private long avatarLow;
    protected String name;
    protected String globalName;
    protected int flags;
    protected volatile Object extra;

    public UserImpl(long id, JDAImpl api) {
        super(id);
        this.api = api;
    }

    @Nonnull
    @Override
    public String getName() {
        return name;
    }

    public UserImpl setName(String name) {
        this.name = name;
        if (name != null && name.equals(this.globalName)) {
            this.globalName = name;
        }
        return this;
    }

    @Nullable
    @Override
    public String getGlobalName() {
        return globalName;
    }

    public UserImpl setGlobalName(String globalName) {
        if (globalName != null && globalName.equals(this.name)) {
            this.globalName = this.name;
        } else {
            this.globalName = globalName;
        }
        return this;
    }

    @Nonnull
    @Override
    public String getDiscriminator() {
        short d = discriminator;
        if (d == 0) {
            return "0000";
        }
        if (d > 0 && d <= 9999) {
            return new String(new char[] {
                (char) ('0' + (d / 1000) % 10),
                (char) ('0' + (d / 100) % 10),
                (char) ('0' + (d / 10) % 10),
                (char) ('0' + (d % 10))
            });
        }
        return Helpers.format("%04d", d);
    }

    public UserImpl setDiscriminator(short discriminator) {
        this.discriminator = discriminator;
        return this;
    }

    @Nullable
    @Override
    public synchronized String getAvatarId() {
        return switch (avatarType) {
            case AVATAR_STATIC -> formatAvatar(false);
            case AVATAR_ANIMATED -> formatAvatar(true);
            case AVATAR_RAW -> getRawAvatarId();
            default -> null;
        };
    }

    public synchronized UserImpl setAvatarId(String avatarId) {
        byte type = getAvatarType(avatarId);
        String rawAvatarId = type == AVATAR_RAW ? avatarId : null;
        if (type == AVATAR_RAW || this.avatarType == AVATAR_RAW) {
            updateExtra(getPrimaryGuild(), getProfile(), getPrivateChannelIdRaw(), rawAvatarId);
        }
        if (type == AVATAR_STATIC || type == AVATAR_ANIMATED) {
            int offset = type == AVATAR_ANIMATED ? 2 : 0;
            this.avatarHigh = HexFormat.fromHexDigitsToLong(avatarId, offset, offset + 16);
            this.avatarLow = HexFormat.fromHexDigitsToLong(avatarId, offset + 16, offset + 32);
        } else {
            this.avatarHigh = 0L;
            this.avatarLow = 0L;
        }
        this.avatarType = type;
        return this;
    }

    /**
     * Equivalent to {@code Objects.equals(getAvatarId(), avatarId)}, without creating a new string.
     */
    public synchronized boolean hasAvatarId(@Nullable String avatarId) {
        byte type = getAvatarType(avatarId);
        if (type != this.avatarType) {
            return false;
        }
        if (type == AVATAR_NONE) {
            return true;
        }
        if (type == AVATAR_RAW) {
            return avatarId.equals(getAvatarId());
        }
        int offset = type == AVATAR_ANIMATED ? 2 : 0;
        return this.avatarHigh == HexFormat.fromHexDigitsToLong(avatarId, offset, offset + 16)
                && this.avatarLow == HexFormat.fromHexDigitsToLong(avatarId, offset + 16, offset + 32);
    }

    private static byte getAvatarType(@Nullable String avatarId) {
        if (avatarId == null) {
            return AVATAR_NONE;
        }
        int length = avatarId.length();
        boolean animated = length == 34 && avatarId.startsWith("a_");
        if (!animated && length != 32) {
            return AVATAR_RAW;
        }
        for (int i = animated ? 2 : 0; i < length; i++) {
            char c = avatarId.charAt(i);
            // Only lowercase digits can be restored to the exact same string
            if ((c < '0' || c > '9') && (c < 'a' || c > 'f')) {
                return AVATAR_RAW;
            }
        }
        return animated ? AVATAR_ANIMATED : AVATAR_STATIC;
    }

    private String formatAvatar(boolean animated) {
        int offset = animated ? 2 : 0;
        byte[] chars = new byte[offset + 32];
        if (animated) {
            chars[0] = 'a';
            chars[1] = '_';
        }
        writeHex(chars, offset, avatarHigh);
        writeHex(chars, offset + 16, avatarLow);
        return new String(chars, StandardCharsets.ISO_8859_1);
    }

    private static void writeHex(byte[] chars, int offset, long value) {
        for (int i = offset + 15; i >= offset; i--) {
            int digit = (int) value & 0xF;
            chars[i] = (byte) (digit < 10 ? '0' + digit : 'a' + digit - 10);
            value >>>= 4;
        }
    }

    @Nonnull
    @Override
    public CacheRestAction<Profile> retrieveProfile() {
        return new DeferredRestAction<>(getJDA(), Profile.class, this::getProfile, () -> {
            Route.CompiledRoute route = Route.Users.GET_USER.compile(getId());
            return new RestActionImpl<>(getJDA(), route, (response, request) -> {
                DataObject json = response.getObject();

                String bannerId = json.getString("banner", null);
                int accentColor = json.getInt("accent_color", User.DEFAULT_ACCENT_COLOR_RAW);

                return new Profile(getIdLong(), bannerId, accentColor);
            });
        });
    }

    public Profile getProfile() {
        Object e = this.extra;
        return e instanceof UserExtras ue ? ue.profile : null;
    }

    public synchronized UserImpl setProfile(Profile profile) {
        updateExtra(getPrimaryGuild(), profile, getPrivateChannelIdRaw(), getRawAvatarId());
        return this;
    }

    private long getPrivateChannelIdRaw() {
        Object e = this.extra;
        return e instanceof UserExtras ue ? ue.privateChannelId : 0L;
    }

    private synchronized void setPrivateChannelIdRaw(long privateChannelId) {
        updateExtra(getPrimaryGuild(), getProfile(), privateChannelId, getRawAvatarId());
    }

    private String getRawAvatarId() {
        return this.extra instanceof UserExtras ue ? ue.rawAvatarId : null;
    }

    // Must be called while holding the monitor of this instance
    private void updateExtra(PrimaryGuild primaryGuild, Profile profile, long privateChannelId, String rawAvatarId) {
        this.extra = profile == null && privateChannelId == 0L && rawAvatarId == null
                ? primaryGuild
                : new UserExtras(primaryGuild, profile, privateChannelId, rawAvatarId);
    }

    @Nonnull
    @Override
    public String getDefaultAvatarId() {
        // Backwards compatibility with old discriminator system
        return discriminator != 0 ? String.valueOf(discriminator % 5) : super.getDefaultAvatarId();
    }

    @Nonnull
    @Override
    public String getAsTag() {
        return getName() + '#' + getDiscriminator();
    }

    @Override
    public boolean hasPrivateChannel() {
        return getPrivateChannelIdRaw() != 0L;
    }

    @Nonnull
    @Override
    public CacheRestAction<PrivateChannel> openPrivateChannel() {
        return new DeferredRestAction<>(getJDA(), PrivateChannel.class, this::getPrivateChannel, () -> {
            Route.CompiledRoute route = Route.Self.CREATE_PRIVATE_CHANNEL.compile();
            DataObject body = DataObject.empty(4).put("recipient_id", getId());
            return new RestActionImpl<>(getJDA(), route, body, (response, request) -> {
                PrivateChannel priv = api.getEntityBuilder().createPrivateChannel(response.getObject(), this);
                UserImpl.this.setPrivateChannelIdRaw(priv.getIdLong());
                return priv;
            });
        });
    }

    public PrivateChannel getPrivateChannel() {
        long pcId = getPrivateChannelIdRaw();
        if (pcId == 0L) {
            return null;
        }
        PrivateChannel channel = getJDA().getPrivateChannelById(pcId);
        return channel != null ? channel : new PrivateChannelImpl(getJDA(), pcId, this);
    }

    public UserImpl setPrivateChannel(PrivateChannel privateChannel) {
        if (privateChannel != null) {
            setPrivateChannelIdRaw(privateChannel.getIdLong());
        }
        return this;
    }

    @Nonnull
    @Override
    public List<Guild> getMutualGuilds() {
        return getJDA().getMutualGuilds(this);
    }

    @Override
    public boolean isBot() {
        return (this.flags & BOT_BIT) != 0;
    }

    // -- Setters --

    public UserImpl setBot(boolean bot) {
        if (bot) {
            this.flags |= BOT_BIT;
        } else {
            this.flags &= ~BOT_BIT;
        }
        return this;
    }

    @Override
    public boolean isSystem() {
        return (this.flags & SYSTEM_BIT) != 0;
    }

    public UserImpl setSystem(boolean system) {
        if (system) {
            this.flags |= SYSTEM_BIT;
        } else {
            this.flags &= ~SYSTEM_BIT;
        }
        return this;
    }

    @Nonnull
    @Override
    public JDAImpl getJDA() {
        return api;
    }

    @Nonnull
    @Override
    public EnumSet<UserFlag> getFlags() {
        return UserFlag.getFlags(getFlagsRaw());
    }

    public UserImpl setFlags(int flags) {
        this.flags = (this.flags & ~PUBLIC_FLAGS_MASK) | (flags & PUBLIC_FLAGS_MASK);
        return this;
    }

    @Override
    public int getFlagsRaw() {
        return this.flags & PUBLIC_FLAGS_MASK;
    }

    @Nullable
    @Override
    public PrimaryGuild getPrimaryGuild() {
        Object e = this.extra;
        if (e instanceof PrimaryGuild pg) {
            return pg;
        }
        if (e instanceof UserExtras ue) {
            return ue.primaryGuild;
        }
        return null;
    }

    public synchronized UserImpl setPrimaryGuild(PrimaryGuild primaryGuild) {
        updateExtra(primaryGuild, getProfile(), getPrivateChannelIdRaw(), getRawAvatarId());
        return this;
    }

    private static final class UserExtras {
        final PrimaryGuild primaryGuild;
        final Profile profile;
        final long privateChannelId;
        final String rawAvatarId;

        UserExtras(PrimaryGuild primaryGuild, Profile profile, long privateChannelId, String rawAvatarId) {
            this.primaryGuild = primaryGuild;
            this.profile = profile;
            this.privateChannelId = privateChannelId;
            this.rawAvatarId = rawAvatarId;
        }
    }

    @Override
    public String toString() {
        return new EntityString(this).setName(name).toString();
    }

    public short getDiscriminatorInt() {
        return discriminator;
    }

    @Override
    public void formatTo(Formatter formatter, int flags, int width, int precision) {
        boolean alt = (flags & FormattableFlags.ALTERNATE) == FormattableFlags.ALTERNATE;
        boolean upper = (flags & FormattableFlags.UPPERCASE) == FormattableFlags.UPPERCASE;
        boolean leftJustified = (flags & FormattableFlags.LEFT_JUSTIFY) == FormattableFlags.LEFT_JUSTIFY;

        String out;
        if (!alt) {
            out = getAsMention();
        } else if (discriminator == 0 && upper) {
            out = getName().toUpperCase(formatter.locale());
        } else if (discriminator == 0) {
            out = getName();
        } else if (upper) {
            out = getAsTag().toUpperCase(formatter.locale());
        } else {
            out = getAsTag();
        }

        MiscUtil.appendTo(formatter, width, precision, leftJustified, out);
    }
}
