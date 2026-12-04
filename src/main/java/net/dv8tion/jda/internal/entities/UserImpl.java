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

import java.util.EnumSet;
import java.util.FormattableFlags;
import java.util.Formatter;
import java.util.List;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

public class UserImpl extends UserSnowflakeImpl implements User {
    private static final int BOT_BIT = 1 << 31;
    private static final int SYSTEM_BIT = 1 << 30;
    private static final int PUBLIC_FLAGS_MASK = ~(BOT_BIT | SYSTEM_BIT);

    protected final JDAImpl api;

    protected short discriminator;
    protected String name;
    protected String globalName;
    protected String avatarId;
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
    public String getAvatarId() {
        return avatarId;
    }

    public UserImpl setAvatarId(String avatarId) {
        this.avatarId = avatarId;
        return this;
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
        PrimaryGuild pg = getPrimaryGuild();
        long pcId = getPrivateChannelIdRaw();
        if (profile == null && pcId == 0L) {
            this.extra = pg;
        } else {
            this.extra = new UserExtras(pg, profile, pcId);
        }
        return this;
    }

    private long getPrivateChannelIdRaw() {
        Object e = this.extra;
        return e instanceof UserExtras ue ? ue.privateChannelId : 0L;
    }

    private synchronized void setPrivateChannelIdRaw(long privateChannelId) {
        PrimaryGuild pg = getPrimaryGuild();
        Profile p = getProfile();
        if (p == null && privateChannelId == 0L) {
            this.extra = pg;
        } else {
            this.extra = new UserExtras(pg, p, privateChannelId);
        }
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
        Object e = this.extra;
        if (e instanceof UserExtras ue) {
            if (ue.profile == null && ue.privateChannelId == 0L) {
                this.extra = primaryGuild;
            } else {
                this.extra = new UserExtras(primaryGuild, ue.profile, ue.privateChannelId);
            }
        } else {
            this.extra = primaryGuild;
        }
        return this;
    }

    private static final class UserExtras {
        final PrimaryGuild primaryGuild;
        final Profile profile;
        final long privateChannelId;

        UserExtras(PrimaryGuild primaryGuild, Profile profile, long privateChannelId) {
            this.primaryGuild = primaryGuild;
            this.profile = profile;
            this.privateChannelId = privateChannelId;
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
