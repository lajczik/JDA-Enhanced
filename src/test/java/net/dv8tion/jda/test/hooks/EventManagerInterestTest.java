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

package net.dv8tion.jda.test.hooks;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.events.GenericEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.session.ShutdownEvent;
import net.dv8tion.jda.api.hooks.AnnotatedEventManager;
import net.dv8tion.jda.api.hooks.EventListener;
import net.dv8tion.jda.api.hooks.IEventManager;
import net.dv8tion.jda.api.hooks.InterfacedEventManager;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.hooks.SubscribeEvent;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.hooks.EventManagerProxy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;

import javax.annotation.Nonnull;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class EventManagerInterestTest {
    private final List<GenericEvent> received = new ArrayList<>();
    private final ReadyEvent ready = mock(ReadyEvent.class);
    private final CustomEvent custom = new CustomEvent();
    private ExecutorService executor;

    private static final class CustomEvent implements GenericEvent {
        @Nonnull
        @Override
        public JDA getJDA() {
            throw new UnsupportedOperationException();
        }

        @Override
        public long getResponseNumber() {
            return 0;
        }

        @Override
        public DataObject getRawData() {
            return null;
        }
    }

    @BeforeEach
    void setup() {
        executor = mock(ExecutorService.class);
        doAnswer(call -> {
                    call.getArgument(0, Runnable.class).run();
                    return null;
                })
                .when(executor)
                .execute(any());
    }

    private void handle(IEventManager manager, GenericEvent event) {
        new EventManagerProxy(manager, executor).handle(event);
    }

    @Test
    void nothingIsScheduledWithoutInterest() {
        handle(new InterfacedEventManager(), custom);
        handle(new AnnotatedEventManager(), custom);

        InterfacedEventManager manager = new InterfacedEventManager();
        manager.register(new ListenerAdapter() {
            @Override
            public void onShutdown(@Nonnull ShutdownEvent event) {
                received.add(event);
            }
        });
        handle(manager, custom);

        verify(executor, never()).execute(any());
        assertThat(received).isEmpty();
    }

    @Test
    void genericAdapterStillReceivesEverything() {
        InterfacedEventManager manager = new InterfacedEventManager();
        manager.register(new ListenerAdapter() {});
        manager.register(new ListenerAdapter() {
            @Override
            public void onGenericEvent(@Nonnull GenericEvent event) {
                received.add(event);
            }
        });
        handle(manager, custom);
        handle(manager, ready);
        assertThat(received).containsExactly(custom, ready);
    }

    @Test
    void plainListenerStillReceivesEverything() {
        InterfacedEventManager manager = new InterfacedEventManager();
        EventListener listener = received::add;
        manager.register(new ListenerAdapter() {});
        manager.register(listener);
        handle(manager, custom);
        assertThat(received).containsExactly(custom);

        manager.unregister(listener);
        handle(manager, custom);
        assertThat(received).hasSize(1);
        verify(executor, times(1)).execute(any());
    }

    @Test
    void subclassesAndCustomManagersAreAlwaysCalled() {
        handle(
                new InterfacedEventManager() {
                    @Override
                    public void handle(@Nonnull GenericEvent event) {
                        received.add(event);
                    }
                },
                custom);
        IEventManager manager = mock(IEventManager.class);
        handle(manager, custom);

        assertThat(received).containsExactly(custom);
        verify(manager).handle(custom);
    }

    @Test
    void annotatedManagerOnlySchedulesSubscribedEvents() {
        AnnotatedEventManager manager = new AnnotatedEventManager();
        manager.register(new CustomSubscriber());
        handle(manager, ready);
        verify(executor, never()).execute(any());
        handle(manager, custom);
        assertThat(received).containsExactly(custom);
    }

    public class CustomSubscriber {
        @SubscribeEvent
        public void onCustom(CustomEvent event) {
            received.add(event);
        }
    }
}
