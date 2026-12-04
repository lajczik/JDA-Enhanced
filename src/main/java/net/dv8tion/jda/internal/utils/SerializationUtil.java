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

import io.netty.buffer.ByteBuf;
import net.dv8tion.jda.api.utils.JsonEngineType;
import net.dv8tion.jda.internal.utils.json.BuiltinJsonEngine;
import net.dv8tion.jda.internal.utils.json.Jackson3Engine;
import net.dv8tion.jda.internal.utils.json.JsonEngine;
import net.dv8tion.jda.internal.utils.json.StringDeduplicator;
import org.slf4j.Logger;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.type.CollectionType;
import tools.jackson.databind.type.MapType;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.util.List;
import java.util.Map;

import javax.annotation.Nonnull;

public class SerializationUtil {
    private static final Logger log = JDALogger.getLog(SerializationUtil.class);
    private static volatile JsonEngine ENGINE = new BuiltinJsonEngine();
    private static volatile boolean lazyParsing;
    private static volatile Jackson3Engine fallbackJackson3;

    public static boolean isLazyParsing() {
        return lazyParsing;
    }

    public static void setLazyParsing(boolean lazy) {
        lazyParsing = lazy;
    }

    @SuppressWarnings("UnsafeReflectiveConstructionCast")
    private static JsonEngine instantiateEngine(String className) throws Exception {
        Class<? extends JsonEngine> clazz = Class.forName(className).asSubclass(JsonEngine.class);
        return clazz.getDeclaredConstructor().newInstance();
    }

    // Returns the active JsonEngine used by this serializer.
    @Nonnull
    public static JsonEngine getEngine() {
        return ENGINE;
    }

    /**
     * Changes the active JSON engine to the specified {@link JsonEngineType}.
     *
     * @param  type
     *         The {@link JsonEngineType} to use
     *
     * @throws IllegalArgumentException
     *         If null is provided
     * @throws IllegalStateException
     *         If the requested engine is not supported on this classpath
     */
    public static void setEngine(@Nonnull JsonEngineType type) {
        Checks.notNull(type, "JsonEngineType");
        setEngine(type.createEngine());
    }

    /**
     * Changes the active JSON engine to the specified {@link JsonEngine}.
     *
     * @param  engine
     *         The {@link JsonEngine} instance to use
     *
     * @throws IllegalArgumentException
     *         If null is provided
     */
    public static void setEngine(@Nonnull JsonEngine engine) {
        Checks.notNull(engine, "JsonEngine");
        log.info("Switching JSON engine to {}", engine.getName());
        ENGINE = engine;
    }

    // Returns the human-readable name of the active JSON engine.
    @Nonnull
    public static String getEngineName() {
        return ENGINE.getName();
    }

    @Nonnull
    public static byte[] toJson(@Nonnull Object data) {
        Checks.notNull(data, "Data");
        return ENGINE.toJson(data);
    }

    @Nonnull
    public static String toJsonString(@Nonnull Object data, boolean pretty) {
        Checks.notNull(data, "Data");
        return ENGINE.toJsonString(data, pretty);
    }

    public static void writeJson(@Nonnull OutputStream out, @Nonnull Object data) {
        Checks.notNull(out, "OutputStream");
        Checks.notNull(data, "Data");
        ENGINE.writeJson(out, data);
    }

    public static void writeJson(@Nonnull ByteBuf target, @Nonnull Object data) {
        Checks.notNull(target, "ByteBuf");
        Checks.notNull(data, "Data");
        ENGINE.writeJson(target, data);
    }

    @Nonnull
    public static <T> T fromJson(@Nonnull Class<T> clazz, @Nonnull byte[] data) {
        Checks.notNull(clazz, "Class");
        Checks.notNull(data, "Data");
        return ENGINE.fromJson(clazz, data);
    }

    public static JsonEngine resolveEngine(String forced) {
        if (forced != null && !forced.isBlank()) {
            JsonEngineType type = JsonEngineType.fromKey(forced.trim());
            if (type != null) {
                if (type.isSupported()) {
                    log.info("Using {} for JSON serialization", type.getKey());
                    return type.createEngine();
                } else {
                    throw new IllegalStateException("JSON engine '" + type
                            + "' explicitly requested but not available on classpath (missing dependency: "
                            + type.getDependencyExample() + ")");
                }
            } else {
                log.warn("Unknown JSON engine key requested: {}. Falling back to default (builtin).", forced);
            }
        }

        // Default is JDA's built-in BuiltinJsonEngine
        log.debug("Using BuiltinJsonEngine for JSON serialization (default)");
        return new BuiltinJsonEngine();
    }

    @Nonnull
    public static Map<String, Object> fromJsonMap(@Nonnull ByteBuf data, boolean deduplicateStrings) {
        return fromJsonMap(data, deduplicateStrings, lazyParsing);
    }

    @Nonnull
    public static Map<String, Object> fromJsonMap(@Nonnull ByteBuf data, boolean deduplicateStrings, boolean lazy) {
        Checks.notNull(data, "ByteBuf");
        return ENGINE.fromJsonMap(data, StringDeduplicator.resolveExplicitOption(deduplicateStrings, log), lazy);
    }

    @Nonnull
    public static Map<String, Object> fromJsonMap(@Nonnull String json, boolean deduplicateStrings) {
        return fromJsonMap(json, deduplicateStrings, lazyParsing);
    }

    @Nonnull
    public static Map<String, Object> fromJsonMap(@Nonnull String json, boolean deduplicateStrings, boolean lazy) {
        Checks.notNull(json, "JSON String");
        return ENGINE.fromJsonMap(json, StringDeduplicator.resolveExplicitOption(deduplicateStrings, log), lazy);
    }

    @Nonnull
    public static Map<String, Object> fromJsonMap(@Nonnull InputStream stream, boolean deduplicateStrings) {
        return fromJsonMap(stream, deduplicateStrings, lazyParsing);
    }

    @Nonnull
    public static Map<String, Object> fromJsonMap(
            @Nonnull InputStream stream, boolean deduplicateStrings, boolean lazy) {
        Checks.notNull(stream, "InputStream");
        return ENGINE.fromJsonMap(stream, StringDeduplicator.resolveExplicitOption(deduplicateStrings, log), lazy);
    }

    @Nonnull
    public static Map<String, Object> fromJsonMap(@Nonnull Reader reader, boolean deduplicateStrings) {
        Checks.notNull(reader, "Reader");
        Map<String, Object> map = ENGINE.fromJsonMap(reader);
        if (StringDeduplicator.resolveExplicitOption(deduplicateStrings, log)) {
            StringDeduplicator.deduplicateMap(map);
        }
        return map;
    }

    @Nonnull
    public static List<Object> fromJsonList(@Nonnull ByteBuf data, boolean deduplicateStrings) {
        return fromJsonList(data, deduplicateStrings, lazyParsing);
    }

    @Nonnull
    public static List<Object> fromJsonList(@Nonnull ByteBuf data, boolean deduplicateStrings, boolean lazy) {
        Checks.notNull(data, "ByteBuf");
        return ENGINE.fromJsonList(data, StringDeduplicator.resolveExplicitOption(deduplicateStrings, log), lazy);
    }

    @Nonnull
    public static List<Object> fromJsonList(@Nonnull String json, boolean deduplicateStrings) {
        return fromJsonList(json, deduplicateStrings, lazyParsing);
    }

    @Nonnull
    public static List<Object> fromJsonList(@Nonnull String json, boolean deduplicateStrings, boolean lazy) {
        Checks.notNull(json, "JSON String");
        return ENGINE.fromJsonList(json, StringDeduplicator.resolveExplicitOption(deduplicateStrings, log), lazy);
    }

    @Nonnull
    public static List<Object> fromJsonList(@Nonnull InputStream stream, boolean deduplicateStrings) {
        return fromJsonList(stream, deduplicateStrings, lazyParsing);
    }

    @Nonnull
    public static List<Object> fromJsonList(@Nonnull InputStream stream, boolean deduplicateStrings, boolean lazy) {
        Checks.notNull(stream, "InputStream");
        return ENGINE.fromJsonList(stream, StringDeduplicator.resolveExplicitOption(deduplicateStrings, log), lazy);
    }

    @Nonnull
    public static String toShallowJsonString(@Nonnull Object object) {
        Checks.notNull(object, "Object");
        return ENGINE.toShallowJsonString(object);
    }

    // --- Backwards Compatibility for Jackson 3 Types ---

    @Nonnull
    public static List<Object> fromJsonList(@Nonnull Reader reader, boolean deduplicateStrings) {
        Checks.notNull(reader, "Reader");
        List<Object> list = ENGINE.fromJsonList(reader);
        if (StringDeduplicator.resolveExplicitOption(deduplicateStrings, log)) {
            StringDeduplicator.deduplicateList(list);
        }
        return list;
    }

    private static Jackson3Engine getOrLoadJackson3() {
        if (ENGINE instanceof Jackson3Engine j3) {
            return j3;
        }
        Jackson3Engine cached = fallbackJackson3;
        if (cached != null) {
            return cached;
        }
        synchronized (SerializationUtil.class) {
            if (fallbackJackson3 == null) {
                try {
                    fallbackJackson3 =
                            (Jackson3Engine) instantiateEngine("net.dv8tion.jda.internal.utils.json.Jackson3Engine");
                } catch (Exception e) {
                    throw new UnsupportedOperationException("Jackson 3.x is not available on the classpath", e);
                }
            }
            return fallbackJackson3;
        }
    }

    @Nonnull
    public static MapType getMapType() {
        return getOrLoadJackson3().getMapType();
    }

    @Nonnull
    public static CollectionType getListType() {
        return getOrLoadJackson3().getListType();
    }

    @Nonnull
    public static ObjectWriter getObjectWriter(boolean pretty) {
        return getOrLoadJackson3().getObjectWriter(pretty);
    }

    @Nonnull
    public static <T> T fromJson(@Nonnull JavaType type, @Nonnull byte[] data) {
        return getOrLoadJackson3().fromJson(type, data);
    }

    @Nonnull
    public static <T> T fromJson(@Nonnull JavaType type, @Nonnull ByteBuf data) {
        return getOrLoadJackson3().fromJson(type, data);
    }

    @Nonnull
    public static <T> T fromJson(@Nonnull JavaType type, @Nonnull InputStream data) {
        return getOrLoadJackson3().fromJson(type, data);
    }

    @Nonnull
    public static <T> T fromJson(@Nonnull JavaType type, @Nonnull Reader data) {
        return getOrLoadJackson3().fromJson(type, data);
    }

    @Nonnull
    public static <T> T fromJson(@Nonnull JavaType type, @Nonnull String data) {
        return getOrLoadJackson3().fromJson(type, data);
    }
}
