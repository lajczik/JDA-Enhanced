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

import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONReader;
import com.alibaba.fastjson2.JSONWriter;
import com.alibaba.fastjson2.modules.ObjectWriterModule;
import com.alibaba.fastjson2.writer.ObjectWriter;
import com.alibaba.fastjson2.writer.ObjectWriterProvider;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufOutputStream;
import it.unimi.dsi.fastutil.objects.Object2ObjectArrayMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.dv8tion.jda.api.exceptions.ParsingException;
import net.dv8tion.jda.api.utils.data.SerializableArray;
import net.dv8tion.jda.api.utils.data.SerializableData;
import net.dv8tion.jda.internal.utils.Checks;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.lang.reflect.Array;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.annotation.Nonnull;

/**
 * JSON engine implementation using Alibaba Fastjson 2.x ({@code com.alibaba.fastjson2}).
 */
public class Fastjson2Engine implements JsonEngine {
    private static final String TRUNCATED_ARRAY = "[…truncated array…]";
    private static final String TRUNCATED_OBJECT = "{…truncated object…}";
    private static final int LAZY_BYTEBUF_THRESHOLD = 256;
    private static final int LAZY_SLICE_MIN_LEN = 32;
    private static final int MAX_RETAINED_SCRATCH = 64 * 1024;

    private static final ThreadLocal<ReadScratch> READ_SCRATCH = ThreadLocal.withInitial(ReadScratch::new);

    private static ByteBufRead leaseByteBufBytes(ByteBuf buf, int start, int readable) {
        if (!Thread.currentThread().isVirtual()) {
            ReadScratch rs = READ_SCRATCH.get();
            if (!rs.inUse) {
                rs.inUse = true;
                byte[] tmp = rs.ensureCapacity(readable);
                buf.getBytes(start, tmp, 0, readable);
                return new ByteBufRead(tmp, rs);
            }
        }
        byte[] tmp = new byte[readable];
        buf.getBytes(start, tmp, 0, readable);
        return new ByteBufRead(tmp, null);
    }

    private static final class ByteBufRead implements AutoCloseable {
        final byte[] bytes;
        private final ReadScratch pooledScratch;

        ByteBufRead(byte[] bytes, ReadScratch pooledScratch) {
            this.bytes = bytes;
            this.pooledScratch = pooledScratch;
        }

        @Override
        public void close() {
            if (pooledScratch != null) {
                pooledScratch.release();
            }
        }
    }

    private static final class ReadScratch {
        byte[] buf = new byte[4096];
        boolean inUse;

        byte[] ensureCapacity(int len) {
            if (buf.length < len) {
                buf = new byte[len];
            }
            return buf;
        }

        void release() {
            if (buf.length > MAX_RETAINED_SCRATCH) {
                buf = new byte[4096];
            }
            inUse = false;
        }
    }

    private final ObjectWriterProvider writerProvider;
    private final JSONWriter.Context compactWriterContext;
    private final JSONWriter.Context prettyWriterContext;
    private final JSONWriter.Context shallowWriterContext;
    private final JSONReader.Context readerContext;

    private final LazySliceDecoder lazyDecoder = new LazySliceDecoder() {
        @Override
        public boolean isRawJson() {
            return true;
        }

        @Override
        public Map<String, Object> decodeObject(
                byte[] utf8, String str, int offset, int length, boolean deduplicateStrings) {
            try {
                if (utf8 != null) {
                    try (JSONReader jr = JSONReader.of(utf8, offset, length, readerContext)) {
                        Map<String, Object> map = parseLazyObject(jr, utf8, null, deduplicateStrings, true);
                        expectEof(jr);
                        return map;
                    }
                }
                try (JSONReader jr = JSONReader.of(str, offset, length, readerContext)) {
                    Map<String, Object> map = parseLazyObject(jr, null, str, deduplicateStrings, true);
                    expectEof(jr);
                    return map;
                }
            } catch (ParsingException ex) {
                throw ex;
            } catch (JSONException ex) {
                throw new ParsingException(ex);
            }
        }

        @Override
        public List<Object> decodeArray(byte[] utf8, String str, int offset, int length, boolean deduplicateStrings) {
            try {
                if (utf8 != null) {
                    try (JSONReader jr = JSONReader.of(utf8, offset, length, readerContext)) {
                        List<Object> list = parseLazyArray(jr, utf8, null, deduplicateStrings, true);
                        expectEof(jr);
                        return list;
                    }
                }
                try (JSONReader jr = JSONReader.of(str, offset, length, readerContext)) {
                    List<Object> list = parseLazyArray(jr, null, str, deduplicateStrings, true);
                    expectEof(jr);
                    return list;
                }
            } catch (ParsingException ex) {
                throw ex;
            } catch (JSONException ex) {
                throw new ParsingException(ex);
            }
        }
    };

    public Fastjson2Engine() {
        this.writerProvider = new ObjectWriterProvider();
        this.writerProvider.register(new ObjectWriterModule() {
            @Override
            @SuppressWarnings("rawtypes")
            public ObjectWriter<?> getObjectWriter(Type objectType, Class objectClass) {
                if (objectClass != null && SerializableData.class.isAssignableFrom(objectClass)) {
                    return (writer, obj, fieldName, fieldType, features) -> {
                        if (obj == null) {
                            writer.writeNull();
                        } else {
                            writer.writeAny(((SerializableData) obj).toData().toMap());
                        }
                    };
                }
                if (objectClass != null && SerializableArray.class.isAssignableFrom(objectClass)) {
                    return (writer, obj, fieldName, fieldType, features) -> {
                        if (obj == null) {
                            writer.writeNull();
                        } else {
                            writer.writeAny(
                                    ((SerializableArray) obj).toDataArray().toList());
                        }
                    };
                }
                return null;
            }
        });
        this.compactWriterContext = new JSONWriter.Context(writerProvider, JSONWriter.Feature.WriteMapNullValue);
        this.prettyWriterContext = new JSONWriter.Context(
                writerProvider,
                JSONWriter.Feature.PrettyFormatWith2Space,
                JSONWriter.Feature.SortMapEntriesByKeys,
                JSONWriter.Feature.WriteMapNullValue);
        this.shallowWriterContext = new JSONWriter.Context(
                writerProvider, JSONWriter.Feature.SortMapEntriesByKeys, JSONWriter.Feature.WriteMapNullValue);
        this.readerContext = new JSONReader.Context(
                JSONReader.Feature.UseNativeObject,
                JSONReader.Feature.UseDoubleForDecimals,
                JSONReader.Feature.DisableReferenceDetect,
                JSONReader.Feature.DisableSingleQuote);
    }

    @Nonnull
    @Override
    public String getName() {
        return "Fastjson 2.x";
    }

    @Nonnull
    @Override
    public byte[] toJson(@Nonnull Object data) {
        Checks.notNull(data, "Data");
        try (JSONWriter writer = JSONWriter.ofUTF8(compactWriterContext)) {
            writer.writeAny(data);
            return writer.getBytes();
        } catch (JSONException ex) {
            throw new ParsingException(ex);
        }
    }

    @Nonnull
    @Override
    public String toJsonString(@Nonnull Object data, boolean pretty) {
        Checks.notNull(data, "Data");
        try (JSONWriter writer = JSONWriter.of(pretty ? prettyWriterContext : compactWriterContext)) {
            writer.writeAny(data);
            return writer.toString();
        } catch (JSONException ex) {
            throw new ParsingException(ex);
        }
    }

    @Override
    public void writeJson(@Nonnull OutputStream out, @Nonnull Object data) {
        Checks.notNull(out, "OutputStream");
        Checks.notNull(data, "Data");
        try (JSONWriter writer = JSONWriter.ofUTF8(compactWriterContext)) {
            writer.writeAny(data);
            writer.flushTo(out);
        } catch (IOException | JSONException ex) {
            throw new ParsingException(ex);
        }
    }

    @Override
    public void writeJson(@Nonnull ByteBuf target, @Nonnull Object data) {
        Checks.notNull(target, "ByteBuf");
        Checks.notNull(data, "Data");
        try (JSONWriter writer = JSONWriter.ofUTF8(compactWriterContext)) {
            writer.writeAny(data);
            writer.flushTo(new ByteBufOutputStream(target));
        } catch (IOException | JSONException ex) {
            throw new ParsingException(ex);
        }
    }

    @Nonnull
    @Override
    public Map<String, Object> fromJsonMap(@Nonnull byte[] data) {
        return fromJsonMap(data, false);
    }

    @Nonnull
    public Map<String, Object> fromJsonMap(@Nonnull byte[] data, boolean deduplicateStrings) {
        return fromJsonMap(data, deduplicateStrings, false);
    }

    @Nonnull
    public Map<String, Object> fromJsonMap(@Nonnull byte[] data, boolean deduplicateStrings, boolean lazy) {
        Checks.notNull(data, "Data");
        try (JSONReader jr = JSONReader.of(data, 0, data.length, readerContext)) {
            return parseMapRoot(jr, data, null, deduplicateStrings, lazy);
        } catch (ParsingException ex) {
            throw ex;
        } catch (JSONException ex) {
            throw new ParsingException(ex);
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
        int readable = data.readableBytes();
        if (lazy && readable >= LAZY_BYTEBUF_THRESHOLD) {
            byte[] owned = new byte[readable];
            data.readBytes(owned);
            return fromJsonMap(owned, deduplicateStrings, true);
        }
        int start = data.readerIndex();
        int end = data.writerIndex();
        try {
            if (data.hasArray()) {
                try (JSONReader jr = JSONReader.of(data.array(), data.arrayOffset() + start, readable, readerContext)) {
                    Map<String, Object> map = parseMapRoot(jr, null, null, deduplicateStrings, false);
                    data.readerIndex(end);
                    return map;
                }
            }
            try (ByteBufRead read = leaseByteBufBytes(data, start, readable);
                    JSONReader jr = JSONReader.of(read.bytes, 0, readable, readerContext)) {
                Map<String, Object> map = parseMapRoot(jr, null, null, deduplicateStrings, false);
                data.readerIndex(end);
                return map;
            }
        } catch (ParsingException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ParsingException(ex);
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
        if (lazy) {
            try {
                return fromJsonMap(stream.readAllBytes(), deduplicateStrings, true);
            } catch (IOException ex) {
                throw new ParsingException(ex);
            }
        }
        try (JSONReader jr = JSONReader.of(stream, StandardCharsets.UTF_8, readerContext)) {
            return parseMapRoot(jr, null, null, deduplicateStrings, false);
        } catch (ParsingException ex) {
            throw ex;
        } catch (JSONException ex) {
            throw new ParsingException(ex);
        }
    }

    @Nonnull
    @Override
    public Map<String, Object> fromJsonMap(@Nonnull Reader reader) {
        Checks.notNull(reader, "Reader");
        try (JSONReader jr = JSONReader.of(reader, readerContext)) {
            return parseMapRoot(jr, null, null, false, false);
        } catch (ParsingException ex) {
            throw ex;
        } catch (JSONException ex) {
            throw new ParsingException(ex);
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
        try (JSONReader jr = JSONReader.of(json, readerContext)) {
            return parseMapRoot(jr, null, lazy ? json : null, deduplicateStrings, lazy);
        } catch (ParsingException ex) {
            throw ex;
        } catch (JSONException ex) {
            throw new ParsingException(ex);
        }
    }

    @Nonnull
    @Override
    public List<Object> fromJsonList(@Nonnull byte[] data) {
        return fromJsonList(data, false);
    }

    @Nonnull
    public List<Object> fromJsonList(@Nonnull byte[] data, boolean deduplicateStrings) {
        return fromJsonList(data, deduplicateStrings, false);
    }

    @Nonnull
    public List<Object> fromJsonList(@Nonnull byte[] data, boolean deduplicateStrings, boolean lazy) {
        Checks.notNull(data, "Data");
        try (JSONReader jr = JSONReader.of(data, 0, data.length, readerContext)) {
            return parseListRoot(jr, data, null, deduplicateStrings, lazy);
        } catch (ParsingException ex) {
            throw ex;
        } catch (JSONException ex) {
            throw new ParsingException(ex);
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
        int readable = data.readableBytes();
        if (lazy && readable >= LAZY_BYTEBUF_THRESHOLD) {
            byte[] owned = new byte[readable];
            data.readBytes(owned);
            return fromJsonList(owned, deduplicateStrings, true);
        }
        int start = data.readerIndex();
        int end = data.writerIndex();
        try {
            if (data.hasArray()) {
                try (JSONReader jr = JSONReader.of(data.array(), data.arrayOffset() + start, readable, readerContext)) {
                    List<Object> list = parseListRoot(jr, null, null, deduplicateStrings, false);
                    data.readerIndex(end);
                    return list;
                }
            }
            try (ByteBufRead read = leaseByteBufBytes(data, start, readable);
                    JSONReader jr = JSONReader.of(read.bytes, 0, readable, readerContext)) {
                List<Object> list = parseListRoot(jr, null, null, deduplicateStrings, false);
                data.readerIndex(end);
                return list;
            }
        } catch (ParsingException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ParsingException(ex);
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
        if (lazy) {
            try {
                return fromJsonList(stream.readAllBytes(), deduplicateStrings, true);
            } catch (IOException ex) {
                throw new ParsingException(ex);
            }
        }
        try (JSONReader jr = JSONReader.of(stream, StandardCharsets.UTF_8, readerContext)) {
            return parseListRoot(jr, null, null, deduplicateStrings, false);
        } catch (ParsingException ex) {
            throw ex;
        } catch (JSONException ex) {
            throw new ParsingException(ex);
        }
    }

    @Nonnull
    @Override
    public List<Object> fromJsonList(@Nonnull Reader reader) {
        Checks.notNull(reader, "Reader");
        try (JSONReader jr = JSONReader.of(reader, readerContext)) {
            return parseListRoot(jr, null, null, false, false);
        } catch (ParsingException ex) {
            throw ex;
        } catch (JSONException ex) {
            throw new ParsingException(ex);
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
        try (JSONReader jr = JSONReader.of(json, readerContext)) {
            return parseListRoot(jr, null, lazy ? json : null, deduplicateStrings, lazy);
        } catch (ParsingException ex) {
            throw ex;
        } catch (JSONException ex) {
            throw new ParsingException(ex);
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
        try (JSONReader jr = JSONReader.of(data, 0, data.length, readerContext)) {
            T result = jr.read(clazz);
            expectEof(jr);
            return result;
        } catch (JSONException ex) {
            throw new ParsingException(ex);
        }
    }

    @Nonnull
    @Override
    public String toShallowJsonString(@Nonnull Object object) {
        Checks.notNull(object, "Object");
        try (JSONWriter writer = JSONWriter.of(shallowWriterContext)) {
            writer.writeAny(pruneOneLevel(object));
            return writer.toString();
        } catch (JSONException ex) {
            throw new ParsingException(ex);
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
                String key = String.valueOf(e.getKey());
                Object val = e.getValue();
                if (val instanceof Map || val instanceof SerializableData) {
                    out.put(key, TRUNCATED_OBJECT);
                } else if (val instanceof Iterable
                        || val instanceof SerializableArray
                        || (val != null && val.getClass().isArray())) {
                    out.put(key, TRUNCATED_ARRAY);
                } else {
                    out.put(key, val);
                }
            }
            return out;
        } else if (obj instanceof Iterable<?> iter) {
            List<Object> out = new ArrayList<>();
            for (Object val : iter) {
                if (val instanceof Map || val instanceof SerializableData) {
                    out.add(TRUNCATED_OBJECT);
                } else if (val instanceof Iterable
                        || val instanceof SerializableArray
                        || (val != null && val.getClass().isArray())) {
                    out.add(TRUNCATED_ARRAY);
                } else {
                    out.add(val);
                }
            }
            return out;
        } else if (obj.getClass().isArray()) {
            int len = Array.getLength(obj);
            List<Object> out = new ArrayList<>(len);
            for (int i = 0; i < len; i++) {
                Object val = Array.get(obj, i);
                if (val instanceof Map || val instanceof SerializableData) {
                    out.add(TRUNCATED_OBJECT);
                } else if (val instanceof Iterable
                        || val instanceof SerializableArray
                        || (val != null && val.getClass().isArray())) {
                    out.add(TRUNCATED_ARRAY);
                } else {
                    out.add(val);
                }
            }
            return out;
        }
        return obj;
    }

    private Map<String, Object> parseMapRoot(
            JSONReader jr, byte[] utf8, String str, boolean deduplicateStrings, boolean lazy) {
        if (!deduplicateStrings && !lazy) {
            if (!jr.isObject()) {
                throw new ParsingException("Expected '{', got '" + jr.current() + "'");
            }
            Map<String, Object> map = jr.readObject();
            expectEof(jr);
            return map;
        }
        Map<String, Object> map = parseLazyObject(jr, utf8, str, deduplicateStrings, lazy);
        expectEof(jr);
        return map;
    }

    @SuppressWarnings("unchecked")
    private List<Object> parseListRoot(
            JSONReader jr, byte[] utf8, String str, boolean deduplicateStrings, boolean lazy) {
        if (!deduplicateStrings && !lazy) {
            if (!jr.isArray()) {
                throw new ParsingException("Expected '[', got '" + jr.current() + "'");
            }
            List<Object> list = (List<Object>) jr.readArray();
            expectEof(jr);
            return list;
        }
        List<Object> list = parseLazyArray(jr, utf8, str, deduplicateStrings, lazy);
        expectEof(jr);
        return list;
    }

    private void expectEof(JSONReader jr) {
        if (!jr.isEnd()) {
            throw new ParsingException("Unexpected trailing JSON content at offset " + jr.getOffset());
        }
    }

    private Map<String, Object> parseLazyObject(
            JSONReader jr, byte[] utf8, String str, boolean deduplicateStrings, boolean lazy) {
        if (!jr.nextIfObjectStart()) {
            throw new ParsingException("Expected '{', got '" + jr.current() + "'");
        }
        Map<String, Object> map = new Object2ObjectOpenHashMap<>(8);
        while (!jr.nextIfObjectEnd()) {
            if (jr.isEnd()) {
                throw new ParsingException("Unexpected EOF in JSON object");
            }
            String key = jr.readFieldName();
            if (key == null) {
                throw new ParsingException("Expected JSON field name at offset " + jr.getOffset());
            }
            Object val = readValue(jr, utf8, str, deduplicateStrings, lazy);
            map.put(key, val);
        }
        return map;
    }

    private List<Object> parseLazyArray(
            JSONReader jr, byte[] utf8, String str, boolean deduplicateStrings, boolean lazy) {
        if (!jr.nextIfArrayStart()) {
            throw new ParsingException("Expected '[', got '" + jr.current() + "'");
        }
        List<Object> list = new ObjectArrayList<>(4);
        while (!jr.nextIfArrayEnd()) {
            if (jr.isEnd()) {
                throw new ParsingException("Unexpected EOF in JSON array");
            }
            list.add(readValue(jr, utf8, str, deduplicateStrings, lazy));
        }
        return list;
    }

    private Object readValue(JSONReader jr, byte[] utf8, String str, boolean deduplicateStrings, boolean lazy) {
        if (jr.nextIfNull()) {
            return null;
        }
        char c = jr.current();
        if (c == '"') {
            String s = jr.readString();
            return deduplicateStrings ? StringDeduplicator.intern(s) : s;
        }
        if (c == '{') {
            return readCompositeObject(jr, utf8, str, deduplicateStrings, lazy);
        }
        if (c == '[') {
            return readCompositeArray(jr, utf8, str, deduplicateStrings, lazy);
        }
        if (c == 't' || c == 'f') {
            return jr.readBoolValue();
        }
        if (jr.isNumber()) {
            return jr.readNumber();
        }
        throw new ParsingException("Unexpected JSON token '" + c + "' at offset " + jr.getOffset());
    }

    private Object readCompositeObject(
            JSONReader jr, byte[] utf8, String str, boolean deduplicateStrings, boolean lazy) {
        if (lazy && (utf8 != null || str != null)) {
            int rawStart = jr.getOffset();
            jr.skipValue();
            int rawEnd = jr.getOffset();
            int endBound = jr.isEnd() ? rawEnd : Math.max(0, rawEnd - 1);
            int start = alignSliceStart(utf8, str, rawStart, '{');
            int end = alignSliceEnd(utf8, str, start, endBound, '}');
            int len = end - start;
            if (len == 2) {
                return new Object2ObjectArrayMap<>();
            }
            if (len >= LAZY_SLICE_MIN_LEN) {
                if (utf8 != null) {
                    return new LazyMap(utf8, start, len, deduplicateStrings, lazyDecoder);
                }
                return new LazyMap(str, start, len, deduplicateStrings, lazyDecoder);
            }
            if (utf8 != null) {
                try (JSONReader sub = JSONReader.of(utf8, start, len, readerContext)) {
                    return parseLazyObject(sub, utf8, null, deduplicateStrings, false);
                }
            }
            try (JSONReader sub = JSONReader.of(str, start, len, readerContext)) {
                return parseLazyObject(sub, null, str, deduplicateStrings, false);
            }
        }
        return parseLazyObject(jr, utf8, str, deduplicateStrings, false);
    }

    private Object readCompositeArray(
            JSONReader jr, byte[] utf8, String str, boolean deduplicateStrings, boolean lazy) {
        if (lazy && (utf8 != null || str != null)) {
            int rawStart = jr.getOffset();
            jr.skipValue();
            int rawEnd = jr.getOffset();
            int endBound = jr.isEnd() ? rawEnd : Math.max(0, rawEnd - 1);
            int start = alignSliceStart(utf8, str, rawStart, '[');
            int end = alignSliceEnd(utf8, str, start, endBound, ']');
            int len = end - start;
            if (len == 2) {
                return new ObjectArrayList<>(0);
            }
            if (len >= LAZY_SLICE_MIN_LEN) {
                if (utf8 != null) {
                    return new LazyList(utf8, start, len, deduplicateStrings, lazyDecoder);
                }
                return new LazyList(str, start, len, deduplicateStrings, lazyDecoder);
            }
            if (utf8 != null) {
                try (JSONReader sub = JSONReader.of(utf8, start, len, readerContext)) {
                    return parseLazyArray(sub, utf8, null, deduplicateStrings, false);
                }
            }
            try (JSONReader sub = JSONReader.of(str, start, len, readerContext)) {
                return parseLazyArray(sub, null, str, deduplicateStrings, false);
            }
        }
        return parseLazyArray(jr, utf8, str, deduplicateStrings, false);
    }

    private static int alignSliceStart(byte[] utf8, String str, int offset, char expected) {
        if (utf8 != null) {
            int i = Math.min(offset, utf8.length);
            while (i > 0 && utf8[i - 1] != (byte) expected) {
                i--;
            }
            return i > 0 ? i - 1 : offset;
        }
        int i = Math.min(offset, str.length());
        while (i > 0 && str.charAt(i - 1) != expected) {
            i--;
        }
        return i > 0 ? i - 1 : offset;
    }

    private static int alignSliceEnd(byte[] utf8, String str, int start, int rawEnd, char expectedClose) {
        if (utf8 != null) {
            int e = Math.min(rawEnd, utf8.length);
            while (e > start && utf8[e - 1] != (byte) expectedClose) {
                e--;
            }
            return e;
        }
        int e = Math.min(rawEnd, str.length());
        while (e > start && str.charAt(e - 1) != expectedClose) {
            e--;
        }
        return e;
    }
}
