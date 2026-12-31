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

import net.dv8tion.jda.api.events.GenericEvent;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.utils.ClassWalker;
import net.dv8tion.jda.internal.utils.JDALogger;
import org.jetbrains.annotations.Unmodifiable;
import org.slf4j.Logger;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import javax.annotation.Nonnull;

/**
 * Implementation for {@link IEventManager
 * IEventManager}
 * which checks for {@link SubscribeEvent
 * SubscribeEvent} annotations on both
 * <b>static</b> and <b>member</b> methods.
 *
 * <p>
 * Listeners for this manager do <u>not</u> need to implement
 * {@link EventListener}
 * <br>
 * Example
 * {@snippet lang = "java":
 * public class Foo {
 *     @SubscribeEvent
 *     public void onMsg(MessageReceivedEvent event) {
 *         System.out.printf("%s: %s\n", event.getAuthor().getName(), event.getMessage().getContentDisplay());
 *     }
 * }
 *}
 *
 * @see InterfacedEventManager
 * @see IEventManager
 * @see SubscribeEvent
 */
public class AnnotatedEventManager implements IEventManager {
    private static final Logger LOGGER = JDALogger.getLog(AnnotatedEventManager.class);
    private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();
    private static final MethodType INVOKER_TYPE = MethodType.methodType(void.class, GenericEvent.class);
    private static final MethodHandle[] EMPTY_INVOKERS = new MethodHandle[0];

    private final Object mutex = new Object();
    private final Set<Object> listeners = new HashSet<>();
    private volatile Map<Class<?>, List<MethodHandle>> methods = Map.of();
    private volatile ConcurrentHashMap<Class<?>, MethodHandle[]> dispatchCache = new ConcurrentHashMap<>();

    @Override
    public void register(@Nonnull Object listener) {
        if (listener.getClass().isArray()) {
            for (Object o : ((Object[]) listener)) {
                register(o);
            }
            return;
        }

        synchronized (mutex) {
            if (listeners.add(listener)) {
                updateMethods();
            }
        }
    }

    @Override
    public void unregister(@Nonnull Object listener) {
        if (listener.getClass().isArray()) {
            for (Object o : ((Object[]) listener)) {
                unregister(o);
            }
            return;
        }

        synchronized (mutex) {
            if (listeners.remove(listener)) {
                updateMethods();
            }
        }
    }

    @Nonnull
    @Override
    @Unmodifiable
    public List<Object> getRegisteredListeners() {
        synchronized (mutex) {
            return List.copyOf(listeners);
        }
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
        return getInvokers(eventClass).length != 0;
    }

    private MethodHandle[] getInvokers(Class<?> eventType) {
        Map<Class<?>, List<MethodHandle>> methodsSnapshot = this.methods;
        if (methodsSnapshot.isEmpty()) {
            return EMPTY_INVOKERS;
        }
        MethodHandle[] invokers = this.dispatchCache.get(eventType);
        if (invokers != null) {
            return invokers;
        }
        return this.dispatchCache.computeIfAbsent(eventType, ec -> {
            List<MethodHandle> resolved = new ArrayList<>();
            for (Class<?> eventClass : ClassWalker.getHierarchy(ec, Object.class)) {
                List<MethodHandle> handlers = methodsSnapshot.get(eventClass);
                if (handlers != null) {
                    resolved.addAll(handlers);
                }
            }
            return resolved.isEmpty() ? EMPTY_INVOKERS : resolved.toArray(EMPTY_INVOKERS);
        });
    }

    @Override
    public void handle(@Nonnull GenericEvent event) {
        MethodHandle[] invokers = getInvokers(event.getClass());
        for (int i = 0; i < invokers.length; i++) {
            try {
                invokers[i].invokeExact(event);
            } catch (Throwable throwable) {
                JDAImpl.LOG.error("One of the EventListeners had an uncaught exception", throwable);
                if (throwable instanceof Error) {
                    throw (Error) throwable;
                }
            }
        }
    }

    private void updateMethods() {
        Map<Class<?>, List<MethodHandle>> newMethods = new HashMap<>();
        for (Object listener : listeners) {
            registerListenerMethods(newMethods, listener);
        }
        this.methods = newMethods.isEmpty() ? Map.of() : Collections.unmodifiableMap(newMethods);
        this.dispatchCache = new ConcurrentHashMap<>();
    }

    private void registerListenerMethods(Map<Class<?>, List<MethodHandle>> targetMethods, Object listener) {
        boolean isClass = listener instanceof Class;
        Class<?> c = isClass ? (Class<?>) listener : listener.getClass();
        Method[] allMethods = c.getDeclaredMethods();
        for (Method m : allMethods) {
            if (!m.isAnnotationPresent(SubscribeEvent.class)) {
                continue;
            }
            // Skip member methods if listener is a Class
            boolean isStatic = Modifier.isStatic(m.getModifiers());
            if (isClass && !isStatic) {
                continue;
            }

            Class<?>[] parameterTypes = m.getParameterTypes();
            if (parameterTypes.length != 1 || !GenericEvent.class.isAssignableFrom(parameterTypes[0])) {
                LOGGER.warn(
                        "Method '{}' annotated with @{} must have at most 1 parameter, which implements GenericEvent",
                        m,
                        SubscribeEvent.class.getSimpleName());
                continue;
            }

            try {
                m.setAccessible(true);
                MethodHandle mh = LOOKUP.unreflect(m);
                if (!isStatic) {
                    mh = mh.bindTo(listener);
                }
                mh = mh.asType(INVOKER_TYPE);
                targetMethods
                        .computeIfAbsent(parameterTypes[0], k -> new ArrayList<>())
                        .add(mh);
            } catch (IllegalAccessException e1) {
                JDAImpl.LOG.error("Couldn't access annotated EventListener method", e1);
            }
        }
    }
}
