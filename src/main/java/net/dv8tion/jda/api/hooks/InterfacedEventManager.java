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

package net.dv8tion.jda.api.hooks;

import net.dv8tion.jda.api.events.Event;
import net.dv8tion.jda.api.events.GenericEvent;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.utils.JDALogger;
import org.jetbrains.annotations.Unmodifiable;

import java.util.Arrays;
import java.util.List;

import javax.annotation.Nonnull;

/**
 * An {@link IEventManager} implementation
 * that uses the {@link EventListener} interface for
 * event listeners.
 *
 * <p>This only accepts listeners that implement {@link EventListener}
 * <br>An adapter implementation is {@link ListenerAdapter} which
 * provides methods for each individual {@link Event}.
 *
 * <p><b>This is the default IEventManager used by JDA</b>
 *
 * @see AnnotatedEventManager
 * @see IEventManager
 */
public class InterfacedEventManager implements IEventManager {
    private static final EventListener[] EMPTY_LISTENERS = new EventListener[0];

    private final Object lock = new Object();
    private volatile EventListener[] listeners = EMPTY_LISTENERS;

    public InterfacedEventManager() {}

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException
     *         If the provided listener does not implement {@link EventListener}
     */
    @Override
    public void register(@Nonnull Object listener) {
        if (!(listener instanceof EventListener)) {
            throw new IllegalArgumentException("Listener must implement EventListener");
        }
        synchronized (lock) {
            EventListener[] current = this.listeners;
            EventListener[] updated = Arrays.copyOf(current, current.length + 1);
            updated[current.length] = (EventListener) listener;
            this.listeners = updated;
        }
    }

    @Override
    public void unregister(@Nonnull Object listener) {
        if (!(listener instanceof EventListener)) {
            //noinspection ConstantConditions
            JDALogger.getLog(getClass())
                    .warn(
                            "Trying to remove a listener that does not implement EventListener: {}",
                            listener == null ? "null" : listener.getClass().getName());
        }

        synchronized (lock) {
            EventListener[] current = this.listeners;
            for (int i = 0; i < current.length; i++) {
                if (current[i].equals(listener)) {
                    int newLen = current.length - 1;
                    EventListener[] updated = newLen == 0 ? EMPTY_LISTENERS : new EventListener[newLen];
                    if (newLen > 0) {
                        System.arraycopy(current, 0, updated, 0, i);
                        System.arraycopy(current, i + 1, updated, i, newLen - i);
                    }
                    this.listeners = updated;
                    break;
                }
            }
        }
    }

    @Nonnull
    @Override
    @Unmodifiable
    public List<Object> getRegisteredListeners() {
        return List.of((Object[]) this.listeners);
    }

    /**
     * Whether any registered listener would currently receive an event of the provided type.
     * <br>This is used to avoid scheduling work for events that nobody listens to.
     *
     * @param  eventClass
     *         The concrete event class
     *
     * @return False, if handling an event of this type has no effect
     */
    public boolean isInterested(@Nonnull Class<? extends GenericEvent> eventClass) {
        for (EventListener listener : this.listeners) {
            if (!(listener instanceof ListenerAdapter adapter) || adapter.isInterested(eventClass)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void handle(@Nonnull GenericEvent event) {
        EventListener[] snapshot = this.listeners;
        for (int i = 0; i < snapshot.length; i++) {
            try {
                snapshot[i].onEvent(event);
            } catch (Throwable throwable) {
                JDAImpl.LOG.error("One of the EventListeners had an uncaught exception", throwable);
                if (throwable instanceof Error) {
                    throw (Error) throwable;
                }
            }
        }
    }
}
