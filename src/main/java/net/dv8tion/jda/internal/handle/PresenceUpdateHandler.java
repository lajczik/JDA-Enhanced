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

package net.dv8tion.jda.internal.handle;

import net.dv8tion.jda.api.OnlineStatus;
import net.dv8tion.jda.api.entities.Activity;
import net.dv8tion.jda.api.entities.ClientType;
import net.dv8tion.jda.api.events.user.UserActivityEndEvent;
import net.dv8tion.jda.api.events.user.UserActivityStartEvent;
import net.dv8tion.jda.api.events.user.update.UserUpdateActivitiesEvent;
import net.dv8tion.jda.api.events.user.update.UserUpdateActivityOrderEvent;
import net.dv8tion.jda.api.events.user.update.UserUpdateOnlineStatusEvent;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import net.dv8tion.jda.api.utils.cache.CacheView;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.entities.EntityBuilder;
import net.dv8tion.jda.internal.entities.GuildImpl;
import net.dv8tion.jda.internal.entities.MemberImpl;
import net.dv8tion.jda.internal.entities.MemberPresenceImpl;
import net.dv8tion.jda.internal.utils.Helpers;
import net.dv8tion.jda.internal.utils.JDALogger;
import net.dv8tion.jda.internal.utils.UnlockHook;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import javax.annotation.Nullable;

public class PresenceUpdateHandler extends SocketHandler {
    private static final Logger log = JDALogger.getLog(PresenceUpdateHandler.class);

    public PresenceUpdateHandler(JDAImpl api) {
        super(api);
    }

    @Override
    protected Long handleInternally(DataObject content, long responseNumber, DataObject allContent) {
        // Ignore events for relationships, presences are guild only to us
        if (content.isNull("guild_id")) {
            log.debug("Received PRESENCE_UPDATE without guild_id. Ignoring event.");
            return null;
        }
        if (!api.isCacheFlagSet(CacheFlag.ACTIVITY)
                && !api.isCacheFlagSet(CacheFlag.CLIENT_STATUS)
                && !api.isCacheFlagSet(CacheFlag.ONLINE_STATUS)) {
            return null;
        }

        // Do a pre-check to see if this is for a Guild, and if it is,
        // if the guild is currently locked or not cached.
        long guildId = content.getUnsignedLong("guild_id");
        if (getJDA().getGuildSetupController().isLocked(guildId)) {
            return guildId;
        }
        GuildImpl guild = (GuildImpl) getJDA().getGuildById(guildId);
        if (guild == null) {
            getJDA().getEventCache().cache(EventCache.Type.GUILD, guildId, responseNumber, allContent, this::handle);
            EventCache.LOG.debug(
                    "Received a PRESENCE_UPDATE for a guild that is not yet cached! GuildId:{} UserId: {}",
                    guildId,
                    content.getObject("user").get("id"));
            return null;
        }

        CacheView.SimpleCacheView<MemberPresenceImpl> presences = guild.getPresenceView();
        if (presences == null) {
            return null; // technically this should be impossible
        }
        DataObject jsonUser = content.getObject("user");
        long userId = jsonUser.getUnsignedLong("id");
        MemberImpl member = (MemberImpl) guild.getMemberById(userId);
        MemberPresenceImpl presence = presences.get(userId);
        OnlineStatus status = OnlineStatus.fromKey(content.getString("status"));
        if (status == OnlineStatus.OFFLINE) {
            if (presence == null) {
                return null;
            }
            presences.remove(userId);
            if (member == null) {
                return null;
            }
        }
        if (presence == null) {
            presence = new MemberPresenceImpl();
            try (UnlockHook lock = presences.writeLock()) {
                presences.getMap().put(userId, presence);
            }
        }

        // Now that we've update the User's info,
        // lets see if we need to set the specific Presence information.
        // This is stored in the Member objects.
        // We set the activities to null to prevent parsing if the cache was disabled
        DataArray activityArray = !getJDA().isCacheFlagSet(CacheFlag.ACTIVITY) || content.isNull("activities")
                ? null
                : content.getArray("activities");
        if (activityArray != null) {
            int len = activityArray.length();
            if (len == 0) {
                handleActivities(List.of(), member, presence, responseNumber);
            } else if (len == 1) {
                Activity single = parseSingleActivity(userId, activityArray);
                if (single != null) {
                    handleActivities(List.of(single), member, presence, responseNumber);
                }
            } else {
                List<Activity> newActivities = new ArrayList<>(len);
                if (parseActivities(userId, activityArray, newActivities)) {
                    handleActivities(List.copyOf(newActivities), member, presence, responseNumber);
                }
            }
        }

        if (status != OnlineStatus.OFFLINE
                && getJDA().isCacheFlagSet(CacheFlag.CLIENT_STATUS)
                && !content.isNull("client_status")) {
            handleClientStatus(content, presence);
        }

        // The member is already cached, so modify the presence values and fire events as needed.

        OnlineStatus oldStatus = presence.getOnlineStatus();
        if (oldStatus != status) {
            presence.setOnlineStatus(status);
            if (member != null) {
                getJDA().getEntityBuilder().updateMemberCache(member);
                getJDA().handleEvent(new UserUpdateOnlineStatusEvent(getJDA(), responseNumber, member, oldStatus));
            }
        }
        return null;
    }

    private Activity parseSingleActivity(long userId, DataArray activityArray) {
        try {
            return EntityBuilder.createActivity(activityArray.getObject(0));
        } catch (Exception ex) {
            logActivityParseFailure(userId, activityArray, ex);
            return null;
        }
    }

    private boolean parseActivities(long userId, DataArray activityArray, List<Activity> newActivities) {
        boolean parsedActivity = false;
        try {
            if (activityArray != null) {
                for (int i = 0; i < activityArray.length(); i++) {
                    newActivities.add(EntityBuilder.createActivity(activityArray.getObject(i)));
                }
                parsedActivity = true;
            }
        } catch (Exception ex) {
            logActivityParseFailure(userId, activityArray, ex);
        }
        return parsedActivity;
    }

    private static void logActivityParseFailure(long userId, DataArray activityArray, Exception ex) {
        if (EntityBuilder.LOG.isDebugEnabled()) {
            EntityBuilder.LOG.warn(
                    "Encountered exception trying to parse a presence! UserID: {} JSON: {}", userId, activityArray, ex);
        } else {
            EntityBuilder.LOG.warn(
                    "Encountered exception trying to parse a presence! UserID: {} Message: {} Enable debug for details",
                    userId,
                    ex.getMessage());
        }
    }

    private void handleActivities(
            List<Activity> newActivities,
            @Nullable MemberImpl member,
            MemberPresenceImpl presence,
            long responseNumber) {
        List<Activity> oldActivities = presence.getActivities();
        if (oldActivities.isEmpty() && newActivities.isEmpty()) {
            return;
        }
        presence.setActivities(newActivities);
        if (member == null) {
            return;
        }
        if (oldActivities.isEmpty()) {
            getJDA().getEntityBuilder().updateMemberCache(member);
            for (int i = 0, n = newActivities.size(); i < n; i++) {
                getJDA().handleEvent(
                                new UserActivityStartEvent(getJDA(), responseNumber, member, newActivities.get(i)));
            }
            getJDA().handleEvent(new UserUpdateActivitiesEvent(getJDA(), responseNumber, member, oldActivities));
            return;
        }
        if (newActivities.isEmpty()) {
            getJDA().getEntityBuilder().updateMemberCache(member);
            for (int i = 0, n = oldActivities.size(); i < n; i++) {
                getJDA().handleEvent(new UserActivityEndEvent(getJDA(), responseNumber, member, oldActivities.get(i)));
            }
            getJDA().handleEvent(new UserUpdateActivitiesEvent(getJDA(), responseNumber, member, oldActivities));
            return;
        }
        int oldSize = oldActivities.size();
        if (oldSize == newActivities.size()) {
            boolean sameOrder = true;
            for (int i = 0; i < oldSize; i++) {
                if (!Objects.equals(oldActivities.get(i), newActivities.get(i))) {
                    sameOrder = false;
                    break;
                }
            }
            if (sameOrder) {
                return;
            }
        }
        boolean unorderedEquals = Helpers.deepEqualsUnordered(oldActivities, newActivities);
        if (unorderedEquals) {
            getJDA().handleEvent(new UserUpdateActivityOrderEvent(getJDA(), responseNumber, oldActivities, member));
        } else {
            getJDA().getEntityBuilder().updateMemberCache(member);
            List<Activity> stoppedActivities = new ArrayList<>(oldActivities); // create modifiable copy
            List<Activity> startedActivities = new ArrayList<>(newActivities.size());
            for (int i = 0, n = newActivities.size(); i < n; i++) {
                Activity activity = newActivities.get(i);
                if (!stoppedActivities.remove(activity)) {
                    startedActivities.add(activity);
                }
            }

            for (int i = 0, n = startedActivities.size(); i < n; i++) {
                getJDA().handleEvent(
                                new UserActivityStartEvent(getJDA(), responseNumber, member, startedActivities.get(i)));
            }

            for (int i = 0, n = stoppedActivities.size(); i < n; i++) {
                getJDA().handleEvent(
                                new UserActivityEndEvent(getJDA(), responseNumber, member, stoppedActivities.get(i)));
            }

            getJDA().handleEvent(new UserUpdateActivitiesEvent(getJDA(), responseNumber, member, oldActivities));
        }
    }

    private void handleClientStatus(DataObject content, MemberPresenceImpl presence) {
        DataObject json = content.getObject("client_status");
        String desktop = json.getString("desktop", null);
        presence.setOnlineStatus(ClientType.DESKTOP, desktop == null ? null : OnlineStatus.fromKey(desktop));
        String mobile = json.getString("mobile", null);
        presence.setOnlineStatus(ClientType.MOBILE, mobile == null ? null : OnlineStatus.fromKey(mobile));
        String web = json.getString("web", null);
        presence.setOnlineStatus(ClientType.WEB, web == null ? null : OnlineStatus.fromKey(web));
    }
}
