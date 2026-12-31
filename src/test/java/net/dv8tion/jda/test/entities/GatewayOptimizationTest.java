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

package net.dv8tion.jda.test.entities;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.dv8tion.jda.api.entities.Activity;
import net.dv8tion.jda.api.entities.RichPresence;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.events.GenericEvent;
import net.dv8tion.jda.api.events.StatusChangeEvent;
import net.dv8tion.jda.api.events.UpdateEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.session.ShutdownEvent;
import net.dv8tion.jda.api.hooks.InterfacedEventManager;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.entities.EntityBuilder;
import net.dv8tion.jda.internal.entities.GuildImpl;
import net.dv8tion.jda.internal.entities.MemberImpl;
import net.dv8tion.jda.internal.entities.MessageMentionsImpl;
import net.dv8tion.jda.internal.entities.SelfUserImpl;
import net.dv8tion.jda.internal.entities.UserImpl;
import net.dv8tion.jda.internal.utils.cache.MemberCacheViewImpl;
import net.dv8tion.jda.internal.utils.cache.SnowflakeCacheViewImpl;
import net.dv8tion.jda.internal.utils.json.LazyMap;
import net.dv8tion.jda.test.IntegrationTest;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GatewayOptimizationTest extends IntegrationTest {
    @Test
    void testListenerAdapterDispatchTableAndInterfacedEventManager() {
        InterfacedEventManager manager = new InterfacedEventManager();
        AtomicInteger shutdownCount = new AtomicInteger();
        AtomicInteger genericCount = new AtomicInteger();
        AtomicInteger ignoredCount = new AtomicInteger();

        ListenerAdapter matchingListener = new ListenerAdapter() {
            @Override
            public void onShutdown(ShutdownEvent event) {
                shutdownCount.incrementAndGet();
            }

            @Override
            public void onGenericEvent(GenericEvent event) {
                genericCount.incrementAndGet();
            }
        };
        ListenerAdapter ignoringListener = new ListenerAdapter() {
            @Override
            public void onReady(ReadyEvent event) {
                ignoredCount.incrementAndGet();
            }
        };
        ListenerAdapter otherListener = new ListenerAdapter() {
            @Override
            public void onStatusChange(StatusChangeEvent event) {
                ignoredCount.incrementAndGet();
            }

            @Override
            public void onGenericUpdate(UpdateEvent<?, ?> event) {
                ignoredCount.incrementAndGet();
            }
        };

        manager.register(ignoringListener);
        manager.register(matchingListener);
        manager.register(otherListener);

        GenericEvent shutdown = new ShutdownEvent(jda, OffsetDateTime.MIN, 1000);
        manager.handle(shutdown);
        manager.handle(shutdown);
        assertThat(shutdownCount.get()).isEqualTo(2);
        assertThat(genericCount.get()).isEqualTo(2);
        assertThat(ignoredCount.get()).isZero();

        manager.unregister(matchingListener);
        manager.handle(shutdown);
        assertThat(shutdownCount.get()).isEqualTo(2);
        assertThat(genericCount.get()).isEqualTo(2);
    }

    @Test
    void testEntityBuilderCreateActivityCustomStatusNonMutatingAndRichPresence() {
        DataObject customJson =
                DataObject.empty().put("name", "Custom Status").put("type", 4).put("state", "Coding in JDA-Enhanced");
        Activity custom = EntityBuilder.createActivity(customJson);
        assertThat(custom.getType()).isEqualTo(Activity.ActivityType.CUSTOM_STATUS);
        assertThat(custom.getName()).isEqualTo("Coding in JDA-Enhanced");
        assertThat(custom.getState()).isNull();
        // Ensure createActivity does not mutate caller DataObject
        assertThat(customJson.hasKey("state")).isTrue();
        assertThat(customJson.getString("state")).isEqualTo("Coding in JDA-Enhanced");

        DataObject plainJson =
                DataObject.empty().put("name", "Minecraft").put("type", 0).put("state", "In Menu");
        Activity plain = EntityBuilder.createActivity(plainJson);
        assertThat(plain.isRich()).isFalse();
        assertThat(plain.getState()).isEqualTo("In Menu");

        DataObject richJson = DataObject.empty()
                .put("name", "Spotify")
                .put("type", 2)
                .put("application_id", 12345L)
                .put("details", "Track")
                .put("state", "Artist")
                .put("timestamps", DataObject.empty().put("start", 100L).put("end", 200L))
                .put(
                        "party",
                        DataObject.empty()
                                .put("id", "p1")
                                .put("size", DataArray.empty().add(1).add(4)))
                .put(
                        "assets",
                        DataObject.empty()
                                .put("small_image", "s_key")
                                .put("small_text", "s_txt")
                                .put("large_image", "l_key")
                                .put("large_text", "l_txt"));
        Activity richAct = EntityBuilder.createActivity(richJson);
        assertThat(richAct).isInstanceOf(RichPresence.class);
        RichPresence rich = richAct.asRichPresence();
        assertThat(rich).isNotNull();
        assertThat(rich.getApplicationIdLong()).isEqualTo(12345L);
        assertThat(rich.getParty()).isNotNull();
        assertThat(rich.getParty().getSize()).isEqualTo(1L);
        assertThat(rich.getParty().getMax()).isEqualTo(4L);
        assertThat(rich.getLargeImage()).isNotNull();
        assertThat(rich.getLargeImage().getText()).isEqualTo("l_txt");
        assertThat(rich.getSmallImage()).isNotNull();
        assertThat(rich.getSmallImage().getKey()).isEqualTo("s_key");
    }

    @Test
    void testMessageMentionsImplOrderAndZeroRetainedRawData() throws Exception {
        EntityBuilder entityBuilder = new EntityBuilder(jda);
        GuildImpl guild = mock(GuildImpl.class);
        when(guild.getJDA()).thenReturn(jda);
        MemberCacheViewImpl membersView = new MemberCacheViewImpl();
        SnowflakeCacheViewImpl<User> usersView = new SnowflakeCacheViewImpl<>(User.class, User::getName);
        when(guild.getMembersView()).thenReturn(membersView);
        when(guild.getMemberById(1001L)).thenAnswer(inv -> membersView.getElementById(1001L));
        when(guild.getMemberById(1002L)).thenAnswer(inv -> membersView.getElementById(1002L));
        when(guild.getMemberById(1003L)).thenAnswer(inv -> membersView.getElementById(1003L));
        when(jda.getUsersView()).thenReturn(usersView);
        when(jda.getUserById(anyLong())).thenAnswer(inv -> usersView.getElementById(inv.<Long>getArgument(0)));
        when(jda.getEntityBuilder()).thenReturn(entityBuilder);
        when(jda.getSelfUser()).thenReturn(new SelfUserImpl(9999L, jda));

        DataObject m1 = DataObject.empty()
                .put("id", "1001")
                .put("username", "alice")
                .put("discriminator", "0")
                .put("member", DataObject.empty().put("roles", DataArray.empty()));
        DataObject m2 = DataObject.empty()
                .put("id", "1002")
                .put("username", "bob")
                .put("discriminator", "0")
                .put("member", DataObject.empty().put("roles", DataArray.empty()));
        DataObject replyNonMember =
                DataObject.empty().put("id", "1003").put("username", "carol").put("discriminator", "0");
        DataArray userMentions = DataArray.empty().add(m1).add(m2).add(replyNonMember);

        // Mention 1002 first, 1001 second in content; 1003 is reply mention not in content
        MessageMentionsImpl mentions = new MessageMentionsImpl(
                jda, guild, "Hello <@1002> and <@1001>", false, userMentions, DataArray.empty());

        assertThat(mentions.getMembers()).extracting(m -> m.getIdLong()).containsExactly(1002L, 1001L);
        assertThat(mentions.getUsers()).extracting(u -> u.getIdLong()).containsExactly(1003L, 1002L, 1001L);
        assertThat(mentions.isMentioned(new UserImpl(1003L, jda))).isTrue();
        assertThat(mentions.isMentioned(new UserImpl(9999L, jda))).isFalse();

        // DM case (guild == null) resolves Users cleanly too
        MessageMentionsImpl dmMentions = new MessageMentionsImpl(
                jda, null, "DM <@1003>", false, DataArray.empty().add(replyNonMember), DataArray.empty());
        assertThat(dmMentions.getMembers()).isEmpty();
        assertThat(dmMentions.getUsers()).extracting(u -> u.getIdLong()).containsExactly(1003L);

        // Verify no field on MessageMentionsImpl retains raw DataObject or LazyMap
        for (Field field : MessageMentionsImpl.class.getDeclaredFields()) {
            field.setAccessible(true);
            Object val = field.get(mentions);
            assertThat(val).isNotInstanceOf(DataObject.class).isNotInstanceOf(LazyMap.class);
            if (val instanceof Long2ObjectMap<?> map) {
                for (Object v : map.values()) {
                    assertThat(v).isNotInstanceOf(DataObject.class).isNotInstanceOf(LazyMap.class);
                    assertThat(v == null || v instanceof MemberImpl || v instanceof UserImpl)
                            .isTrue();
                }
            }
            if (val instanceof Map<?, ?> map) {
                for (Object v : map.values()) {
                    assertThat(v).isNotInstanceOf(DataObject.class).isNotInstanceOf(LazyMap.class);
                }
            }
        }
    }
}
