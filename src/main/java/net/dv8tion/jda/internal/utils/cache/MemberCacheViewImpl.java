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

package net.dv8tion.jda.internal.utils.cache;

import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.utils.MiscUtil;
import net.dv8tion.jda.api.utils.cache.MemberCacheView;
import net.dv8tion.jda.internal.utils.Checks;

import java.util.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

public class MemberCacheViewImpl extends SnowflakeCacheViewImpl<Member> implements MemberCacheView {
    public MemberCacheViewImpl() {
        super(Member.class, Member::getEffectiveName);
    }

    @Override
    public Member getElementById(long id) {
        return get(id);
    }

    @Nonnull
    @Override
    public List<Member> getElementsByUsername(@Nonnull String name, boolean ignoreCase) {
        Checks.notEmpty(name, "Name");
        List<Member> members = null;
        Member single = null;
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            if (elements.isEmpty()) {
                return List.of();
            }
            for (Member member : elements.values()) {
                String nick = member.getUser().getName();
                if (equals(ignoreCase, nick, name)) {
                    if (single == null && members == null) {
                        single = member;
                    } else {
                        if (members == null) {
                            members = new ArrayList<>(4);
                            members.add(single);
                            single = null;
                        }
                        members.add(member);
                    }
                }
            }
        } finally {
            readLock.unlock();
        }
        if (single != null) {
            return List.of(single);
        }
        return members == null ? List.of() : Collections.unmodifiableList(members);
    }

    @Nonnull
    @Override
    public List<Member> getElementsByNickname(@Nullable String name, boolean ignoreCase) {
        List<Member> members = null;
        Member single = null;
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            if (elements.isEmpty()) {
                return List.of();
            }
            for (Member member : elements.values()) {
                String nick = member.getNickname();
                boolean matched = nick == null ? name == null : equals(ignoreCase, nick, name);
                if (matched) {
                    if (single == null && members == null) {
                        single = member;
                    } else {
                        if (members == null) {
                            members = new ArrayList<>(4);
                            members.add(single);
                            single = null;
                        }
                        members.add(member);
                    }
                }
            }
        } finally {
            readLock.unlock();
        }
        if (single != null) {
            return List.of(single);
        }
        return members == null ? List.of() : Collections.unmodifiableList(members);
    }

    @Nonnull
    @Override
    public List<Member> getElementsWithRoles(@Nonnull Role... roles) {
        Checks.noneNull(roles, "Roles");
        if (roles.length == 0) {
            return asList();
        }
        if (isEmpty()) {
            return List.of();
        }
        long[] roleIds = new long[roles.length];
        int count = 0;
        for (Role role : roles) {
            if (!role.isPublicRole()) {
                roleIds[count++] = role.getIdLong();
            }
        }
        if (count == 0) {
            return asList();
        }
        return getElementsWithRoles(count == roleIds.length ? roleIds : Arrays.copyOf(roleIds, count));
    }

    @Nonnull
    @Override
    public List<Member> getElementsWithRoles(@Nonnull Collection<Role> roles) {
        Checks.noneNull(roles, "Roles");
        if (roles.isEmpty()) {
            return asList();
        }
        if (isEmpty()) {
            return List.of();
        }

        long[] roleIds = new long[roles.size()];
        int count = 0;
        for (Role role : roles) {
            if (!role.isPublicRole()) {
                roleIds[count++] = role.getIdLong();
            }
        }
        if (count == 0) {
            return asList();
        }
        return getElementsWithRoles(count == roleIds.length ? roleIds : Arrays.copyOf(roleIds, count));
    }

    @Nonnull
    @Override
    public List<Member> getElementsWithRoles(@Nonnull long... roleIds) {
        Checks.notNull(roleIds, "Role IDs");
        if (roleIds.length == 0) {
            return asList();
        }
        List<Member> members = null;
        Member single = null;
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            if (elements.isEmpty()) {
                return List.of();
            }
            if (roleIds.length > 1) {
                for (Member member : elements.values()) {
                    if (member.hasAllRoles(roleIds)) {
                        if (single == null && members == null) {
                            single = member;
                        } else {
                            if (members == null) {
                                members = new ArrayList<>(4);
                                members.add(single);
                                single = null;
                            }
                            members.add(member);
                        }
                    }
                }
            } else {
                long roleId = roleIds[0];
                for (Member member : elements.values()) {
                    if (member.hasRole(roleId)) {
                        if (single == null && members == null) {
                            single = member;
                        } else {
                            if (members == null) {
                                members = new ArrayList<>(4);
                                members.add(single);
                                single = null;
                            }
                            members.add(member);
                        }
                    }
                }
            }
        } finally {
            readLock.unlock();
        }
        if (single != null) {
            return List.of(single);
        }
        return members == null ? List.of() : Collections.unmodifiableList(members);
    }

    @Nonnull
    @Override
    public List<Member> getElementsWithAnyRole(@Nonnull Role... roles) {
        Checks.noneNull(roles, "Roles");
        if (roles.length == 0) {
            return List.of();
        }
        if (isEmpty()) {
            return List.of();
        }
        long[] roleIds = new long[roles.length];
        for (int i = 0; i < roles.length; i++) {
            Role role = roles[i];
            if (role.isPublicRole()) {
                return asList();
            }
            roleIds[i] = role.getIdLong();
        }
        return getElementsWithAnyRole(roleIds);
    }

    @Nonnull
    @Override
    public List<Member> getElementsWithAnyRole(@Nonnull Collection<Role> roles) {
        Checks.noneNull(roles, "Roles");
        if (roles.isEmpty()) {
            return List.of();
        }
        if (isEmpty()) {
            return List.of();
        }

        long[] roleIds = new long[roles.size()];
        int i = 0;
        for (Role role : roles) {
            if (role.isPublicRole()) {
                return asList();
            }
            roleIds[i++] = role.getIdLong();
        }
        return getElementsWithAnyRole(roleIds);
    }

    @Nonnull
    @Override
    public List<Member> getElementsWithAnyRole(@Nonnull long... roleIds) {
        Checks.notNull(roleIds, "Role IDs");
        if (roleIds.length == 0) {
            return List.of();
        }
        List<Member> members = null;
        Member single = null;
        ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
        MiscUtil.tryLock(readLock);
        try {
            onAcquireReadLock();
            if (elements.isEmpty()) {
                return List.of();
            }
            if (roleIds.length > 1) {
                for (Member member : elements.values()) {
                    if (member.hasAnyRole(roleIds)) {
                        if (single == null && members == null) {
                            single = member;
                        } else {
                            if (members == null) {
                                members = new ArrayList<>(4);
                                members.add(single);
                                single = null;
                            }
                            members.add(member);
                        }
                    }
                }
            } else {
                long roleId = roleIds[0];
                for (Member member : elements.values()) {
                    if (member.hasRole(roleId)) {
                        if (single == null && members == null) {
                            single = member;
                        } else {
                            if (members == null) {
                                members = new ArrayList<>(4);
                                members.add(single);
                                single = null;
                            }
                            members.add(member);
                        }
                    }
                }
            }
        } finally {
            readLock.unlock();
        }
        if (single != null) {
            return List.of(single);
        }
        return members == null ? List.of() : Collections.unmodifiableList(members);
    }
}
