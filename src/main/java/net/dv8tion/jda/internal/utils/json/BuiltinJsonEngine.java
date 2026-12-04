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

package net.dv8tion.jda.internal.utils.json;

import io.netty.buffer.ByteBuf;
import net.dv8tion.jda.api.exceptions.ParsingException;
import net.dv8tion.jda.api.utils.data.SerializableArray;
import net.dv8tion.jda.api.utils.data.SerializableData;
import net.dv8tion.jda.internal.utils.Checks;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.annotation.Nonnull;

/**
 * Default zero-dependency JSON engine implementation backed directly by {@link BuiltinJsonCodec}.
 */
public class BuiltinJsonEngine implements JsonEngine {
    private static final String TRUNCATED_ARRAY = "[…truncated array…]";
    private static final String TRUNCATED_OBJECT = "{…truncated object…}";

    @Nonnull
    @Override
    public String getName() {
        return "builtin";
    }

    @Nonnull
    @Override
    public byte[] toJson(@Nonnull Object data) {
        Checks.notNull(data, "Data");
        try {
            return BuiltinJsonCodec.toJsonBytes(data);
        } catch (BuiltinJsonCodec.UnsupportedTypeException ex) {
            throw new ParsingException(
                    "Failed to serialize to JSON bytes (builtin engine does not support "
                            + data.getClass().getName() + ")",
                    ex);
        } catch (ParsingException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ParsingException("Failed to serialize to JSON bytes", ex);
        }
    }

    @Nonnull
    @Override
    public String toJsonString(@Nonnull Object data, boolean pretty) {
        Checks.notNull(data, "Data");
        try {
            return BuiltinJsonCodec.toJsonString(data, pretty);
        } catch (BuiltinJsonCodec.UnsupportedTypeException ex) {
            throw new ParsingException(
                    "Failed to serialize to JSON string (builtin engine does not support "
                            + data.getClass().getName() + ")",
                    ex);
        } catch (ParsingException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ParsingException("Failed to serialize to JSON string", ex);
        }
    }

    @Override
    public void writeJson(@Nonnull OutputStream out, @Nonnull Object data) {
        Checks.notNull(out, "OutputStream");
        Checks.notNull(data, "Data");
        try {
            BuiltinJsonCodec.writeValue(out, data);
        } catch (BuiltinJsonCodec.UnsupportedTypeException ex) {
            throw new ParsingException(
                    "Failed to write JSON to OutputStream (builtin engine does not support "
                            + data.getClass().getName() + ")",
                    ex);
        } catch (ParsingException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ParsingException("Failed to write JSON to OutputStream", ex);
        }
    }

    @Override
    public void writeJson(@Nonnull ByteBuf target, @Nonnull Object data) {
        Checks.notNull(target, "ByteBuf");
        Checks.notNull(data, "Data");
        int savedWriterIndex = target.writerIndex();
        try {
            BuiltinJsonCodec.writeValue(target, data);
        } catch (BuiltinJsonCodec.UnsupportedTypeException ex) {
            target.writerIndex(savedWriterIndex);
            throw new ParsingException(
                    "Failed to write JSON to ByteBuf (builtin engine does not support "
                            + data.getClass().getName() + ")",
                    ex);
        } catch (ParsingException ex) {
            target.writerIndex(savedWriterIndex);
            throw ex;
        } catch (Exception ex) {
            target.writerIndex(savedWriterIndex);
            throw new ParsingException("Failed to write JSON to ByteBuf", ex);
        }
    }

    @Nonnull
    @Override
    public Map<String, Object> fromJsonMap(@Nonnull byte[] data) {
        Checks.notNull(data, "Data");
        try {
            return BuiltinJsonCodec.parseMap(data, 0, data.length, false, false);
        } catch (Exception ex) {
            throw new ParsingException("Failed to parse JSON map from bytes", ex);
        }
    }

    @Nonnull
    @Override
    public Map<String, Object> fromJsonMap(@Nonnull ByteBuf data) {
        return fromJsonMap(data, false);
    }

    @Nonnull
    @Override
    public Map<String, Object> fromJsonMap(@Nonnull ByteBuf data, boolean deduplicateStrings) {
        return fromJsonMap(data, deduplicateStrings, false);
    }

    @Nonnull
    @Override
    public Map<String, Object> fromJsonMap(@Nonnull ByteBuf data, boolean deduplicateStrings, boolean lazy) {
        Checks.notNull(data, "Data");
        try {
            return BuiltinJsonCodec.parseMap(data, deduplicateStrings, lazy);
        } catch (ParsingException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ParsingException("Failed to parse JSON map from ByteBuf", ex);
        }
    }

    @Nonnull
    @Override
    public Map<String, Object> fromJsonMap(@Nonnull InputStream stream) {
        return fromJsonMap(stream, false);
    }

    @Nonnull
    @Override
    public Map<String, Object> fromJsonMap(@Nonnull InputStream stream, boolean deduplicateStrings) {
        return fromJsonMap(stream, deduplicateStrings, false);
    }

    @Nonnull
    @Override
    public Map<String, Object> fromJsonMap(@Nonnull InputStream stream, boolean deduplicateStrings, boolean lazy) {
        Checks.notNull(stream, "InputStream");
        try {
            return BuiltinJsonCodec.parseMap(stream, deduplicateStrings, lazy);
        } catch (Exception ex) {
            throw new ParsingException("Failed to parse JSON map from InputStream", ex);
        }
    }

    @Nonnull
    @Override
    public Map<String, Object> fromJsonMap(@Nonnull Reader reader) {
        Checks.notNull(reader, "Reader");
        try {
            return BuiltinJsonCodec.parseMap(reader);
        } catch (Exception ex) {
            throw new ParsingException("Failed to parse JSON map from Reader", ex);
        }
    }

    @Nonnull
    @Override
    public Map<String, Object> fromJsonMap(@Nonnull String json) {
        return fromJsonMap(json, false);
    }

    @Nonnull
    @Override
    public Map<String, Object> fromJsonMap(@Nonnull String json, boolean deduplicateStrings) {
        return fromJsonMap(json, deduplicateStrings, false);
    }

    @Nonnull
    @Override
    public Map<String, Object> fromJsonMap(@Nonnull String json, boolean deduplicateStrings, boolean lazy) {
        Checks.notNull(json, "JSON String");
        try {
            return BuiltinJsonCodec.parseMap(json, deduplicateStrings, lazy);
        } catch (Exception ex) {
            throw new ParsingException("Failed to parse JSON map from String", ex);
        }
    }

    @Nonnull
    @Override
    public List<Object> fromJsonList(@Nonnull byte[] data) {
        Checks.notNull(data, "Data");
        try {
            return BuiltinJsonCodec.parseList(data, 0, data.length, false, false);
        } catch (Exception ex) {
            throw new ParsingException("Failed to parse JSON list from bytes", ex);
        }
    }

    @Nonnull
    @Override
    public List<Object> fromJsonList(@Nonnull ByteBuf data) {
        return fromJsonList(data, false);
    }

    @Nonnull
    @Override
    public List<Object> fromJsonList(@Nonnull ByteBuf data, boolean deduplicateStrings) {
        return fromJsonList(data, deduplicateStrings, false);
    }

    @Nonnull
    @Override
    public List<Object> fromJsonList(@Nonnull ByteBuf data, boolean deduplicateStrings, boolean lazy) {
        Checks.notNull(data, "Data");
        try {
            return BuiltinJsonCodec.parseList(data, deduplicateStrings, lazy);
        } catch (ParsingException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ParsingException("Failed to parse JSON list from ByteBuf", ex);
        }
    }

    @Nonnull
    @Override
    public List<Object> fromJsonList(@Nonnull InputStream stream) {
        return fromJsonList(stream, false);
    }

    @Nonnull
    @Override
    public List<Object> fromJsonList(@Nonnull InputStream stream, boolean deduplicateStrings) {
        return fromJsonList(stream, deduplicateStrings, false);
    }

    @Nonnull
    @Override
    public List<Object> fromJsonList(@Nonnull InputStream stream, boolean deduplicateStrings, boolean lazy) {
        Checks.notNull(stream, "InputStream");
        try {
            return BuiltinJsonCodec.parseList(stream, deduplicateStrings, lazy);
        } catch (Exception ex) {
            throw new ParsingException("Failed to parse JSON list from InputStream", ex);
        }
    }

    @Nonnull
    @Override
    public List<Object> fromJsonList(@Nonnull Reader reader) {
        Checks.notNull(reader, "Reader");
        try {
            return BuiltinJsonCodec.parseList(reader);
        } catch (Exception ex) {
            throw new ParsingException("Failed to parse JSON list from Reader", ex);
        }
    }

    @Nonnull
    @Override
    public List<Object> fromJsonList(@Nonnull String json) {
        return fromJsonList(json, false);
    }

    @Nonnull
    @Override
    public List<Object> fromJsonList(@Nonnull String json, boolean deduplicateStrings) {
        return fromJsonList(json, deduplicateStrings, false);
    }

    @Nonnull
    @Override
    public List<Object> fromJsonList(@Nonnull String json, boolean deduplicateStrings, boolean lazy) {
        Checks.notNull(json, "JSON String");
        try {
            return BuiltinJsonCodec.parseList(json, deduplicateStrings, lazy);
        } catch (Exception ex) {
            throw new ParsingException("Failed to parse JSON list from String", ex);
        }
    }

    @Nonnull
    @Override
    @SuppressWarnings("unchecked")
    public <T> T fromJson(@Nonnull Class<T> clazz, @Nonnull byte[] data) {
        Checks.notNull(clazz, "Class");
        Checks.notNull(data, "Data");
        if (Map.class.isAssignableFrom(clazz)) {
            return (T) fromJsonMap(data);
        } else if (List.class.isAssignableFrom(clazz)) {
            return (T) fromJsonList(data);
        }
        throw new UnsupportedOperationException(
                "builtin JSON engine does not support POJO deserialization for " + clazz.getName());
    }

    @Nonnull
    @Override
    public String toShallowJsonString(@Nonnull Object object) {
        Checks.notNull(object, "Object");
        try {
            return BuiltinJsonCodec.toJsonString(pruneOneLevel(object), false);
        } catch (Exception ex) {
            throw new ParsingException("Failed to serialize shallow JSON string", ex);
        }
    }

    private Object pruneOneLevel(Object obj) {
        if (obj instanceof SerializableData sd) {
            obj = sd.toData().toMap();
        } else if (obj instanceof SerializableArray sa) {
            obj = sa.toDataArray().toList();
        }
        if (obj instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                out.put(String.valueOf(e.getKey()), truncateNested(e.getValue()));
            }
            return out;
        } else if (obj instanceof Iterable<?> iter) {
            List<Object> out = new ArrayList<>();
            for (Object val : iter) {
                out.add(truncateNested(val));
            }
            return out;
        } else if (obj != null && obj.getClass().isArray()) {
            int len = Array.getLength(obj);
            List<Object> out = new ArrayList<>(len);
            for (int i = 0; i < len; i++) {
                out.add(truncateNested(Array.get(obj, i)));
            }
            return out;
        }
        return obj;
    }

    private static Object truncateNested(Object val) {
        if (val instanceof Map || val instanceof SerializableData) {
            return TRUNCATED_OBJECT;
        }
        if (val instanceof Iterable
                || val instanceof SerializableArray
                || (val != null && val.getClass().isArray())) {
            return TRUNCATED_ARRAY;
        }
        return val;
    }
}
