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

import net.dv8tion.jda.api.OnlineStatus;
import net.dv8tion.jda.api.entities.Activity;
import net.dv8tion.jda.api.entities.ClientType;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;

public class MemberPresenceImpl {
    private static final OnlineStatus[] STATUSES = OnlineStatus.values();
    private static final ClientType[] CLIENT_TYPES = ClientType.values();
    private static final int OFFLINE_ORD = OnlineStatus.OFFLINE.ordinal();
    private static final int DEFAULT_STATUS_MASK =
            OFFLINE_ORD | (OFFLINE_ORD << 3) | (OFFLINE_ORD << 6) | (OFFLINE_ORD << 9) | (OFFLINE_ORD << 12);

    private List<Activity> activities = List.of();
    // Bits 0..2 = overall status, bits 3..14 = 3 bits per ClientType ordinal
    private volatile int statusMask = DEFAULT_STATUS_MASK;

    public List<Activity> getActivities() {
        return activities;
    }

    public void setActivities(List<Activity> activities) {
        this.activities = activities;
    }

    public EnumMap<ClientType, OnlineStatus> getClientStatus() {
        EnumMap<ClientType, OnlineStatus> map = new EnumMap<>(ClientType.class);
        for (ClientType type : CLIENT_TYPES) {
            OnlineStatus s = getOnlineStatus(type);
            if (s != OnlineStatus.OFFLINE) {
                map.put(type, s);
            }
        }
        return map;
    }

    public void setClientStatus(EnumMap<ClientType, OnlineStatus> clientStatus) {
        int mask = statusMask & 0x7;
        for (ClientType type : CLIENT_TYPES) {
            OnlineStatus s = clientStatus != null ? clientStatus.get(type) : null;
            int ord = (s != null ? s : OnlineStatus.OFFLINE).ordinal();
            mask |= (ord << ((type.ordinal() + 1) * 3));
        }
        this.statusMask = mask;
    }

    public OnlineStatus getOnlineStatus() {
        return STATUSES[statusMask & 0x7];
    }

    public void setOnlineStatus(OnlineStatus status) {
        int ord = (status != null ? status : OnlineStatus.OFFLINE).ordinal();
        this.statusMask = (this.statusMask & ~0x7) | ord;
    }

    public OnlineStatus getOnlineStatus(ClientType type) {
        int shift = (type.ordinal() + 1) * 3;
        return STATUSES[(statusMask >>> shift) & 0x7];
    }

    public EnumSet<ClientType> getActiveClients() {
        EnumSet<ClientType> clients = EnumSet.noneOf(ClientType.class);
        for (ClientType type : CLIENT_TYPES) {
            int shift = (type.ordinal() + 1) * 3;
            if (((statusMask >>> shift) & 0x7) != OFFLINE_ORD) {
                clients.add(type);
            }
        }
        return clients;
    }

    public void setOnlineStatus(ClientType type, OnlineStatus clientStatus) {
        int shift = (type.ordinal() + 1) * 3;
        int ord = (clientStatus != null ? clientStatus : OnlineStatus.OFFLINE).ordinal();
        this.statusMask = (this.statusMask & ~(0x7 << shift)) | (ord << shift);
    }
}
