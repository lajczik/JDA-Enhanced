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

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.core.util.JsonRecyclerPools;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.type.CollectionType;
import com.fasterxml.jackson.databind.type.MapType;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufInputStream;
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
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import javax.annotation.Nonnull;

/**
 * JSON engine implementation using Jackson 2.x ({@code com.fasterxml.jackson}).
 */
public class Jackson2Engine implements JsonEngine {
    private static final String TRUNCATED_ARRAY = "[…truncated array…]";
    private static final String TRUNCATED_OBJECT = "{…truncated object…}";
    private static final int LAZY_BYTEBUF_THRESHOLD = 256;
    private static final int LAZY_SLICE_MIN_LEN = 32;

    private final JsonFactory jsonFactory;
    private final ObjectMapper mapper;
    private final MapType mapType;
    private final CollectionType listType;
    private final ObjectWriter compactWriter;
    private final ObjectWriter prettyWriter;
    private final ObjectWriter shallowWriter;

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
                    try (JsonParser p = jsonFactory.createParser(utf8, offset, length)) {
                        Map<String, Object> map = parseLazyObject(p, utf8, null, offset, deduplicateStrings, true);
                        expectEof(p);
                        return map;
                    }
                }
                try (JsonParser p = jsonFactory.createParser(new CharSliceReader(str, offset, length))) {
                    Map<String, Object> map = parseLazyObject(p, null, str, offset, deduplicateStrings, true);
                    expectEof(p);
                    return map;
                }
            } catch (Exception ex) {
                throw new ParsingException(ex);
            }
        }

        @Override
        public List<Object> decodeArray(byte[] utf8, String str, int offset, int length, boolean deduplicateStrings) {
            try {
                if (utf8 != null) {
                    try (JsonParser p = jsonFactory.createParser(utf8, offset, length)) {
                        List<Object> list = parseLazyArray(p, utf8, null, offset, deduplicateStrings, true);
                        expectEof(p);
                        return list;
                    }
                }
                try (JsonParser p = jsonFactory.createParser(new CharSliceReader(str, offset, length))) {
                    List<Object> list = parseLazyArray(p, null, str, offset, deduplicateStrings, true);
                    expectEof(p);
                    return list;
                }
            } catch (Exception ex) {
                throw new ParsingException(ex);
            }
        }
    };

    public Jackson2Engine() {
        SimpleModule module = new SimpleModule();
        module.addAbstractTypeMapping(Map.class, Object2ObjectOpenHashMap.class);
        module.addAbstractTypeMapping(List.class, ObjectArrayList.class);
        this.jsonFactory = JsonFactory.builder()
                .recyclerPool(JsonRecyclerPools.threadLocalPool())
                .enable(StreamReadFeature.USE_FAST_DOUBLE_PARSER, StreamReadFeature.USE_FAST_BIG_NUMBER_PARSER)
                .enable(StreamWriteFeature.USE_FAST_DOUBLE_WRITER)
                .build();
        this.mapper = JsonMapper.builder(jsonFactory).addModule(module).build();
        this.mapType =
                mapper.getTypeFactory().constructMapType(Object2ObjectOpenHashMap.class, String.class, Object.class);
        this.listType = mapper.getTypeFactory().constructRawCollectionType(ObjectArrayList.class);
        this.compactWriter = mapper.writer();
        this.prettyWriter = mapper.writerWithDefaultPrettyPrinter()
                .with(SerializationFeature.INDENT_OUTPUT)
                .with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        this.shallowWriter = this.compactWriter.with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    }

    @Nonnull
    @Override
    public String getName() {
        return "Jackson 2.x";
    }

    @Nonnull
    public ObjectMapper getMapper() {
        return mapper;
    }

    @Nonnull
    public MapType getMapType() {
        return mapType;
    }

    @Nonnull
    public CollectionType getListType() {
        return listType;
    }

    @Nonnull
    @Override
    public byte[] toJson(@Nonnull Object data) {
        Checks.notNull(data, "Data");
        try {
            return mapper.writeValueAsBytes(data);
        } catch (Exception ex) {
            throw new ParsingException(ex);
        }
    }

    @Nonnull
    @Override
    public String toJsonString(@Nonnull Object data, boolean pretty) {
        Checks.notNull(data, "Data");
        try {
            ObjectWriter writer = getObjectWriter(pretty);
            return writer.writeValueAsString(data);
        } catch (JsonProcessingException ex) {
            throw new ParsingException(ex);
        }
    }

    @Nonnull
    public ObjectWriter getObjectWriter(boolean pretty) {
        return pretty ? prettyWriter : compactWriter;
    }

    @Override
    public void writeJson(@Nonnull OutputStream out, @Nonnull Object data) {
        Checks.notNull(out, "OutputStream");
        Checks.notNull(data, "Data");
        try {
            mapper.writeValue(out, data);
        } catch (Exception ex) {
            throw new ParsingException(ex);
        }
    }

    @Override
    public void writeJson(@Nonnull ByteBuf target, @Nonnull Object data) {
        Checks.notNull(target, "ByteBuf");
        Checks.notNull(data, "Data");
        try (ByteBufOutputStream out = new ByteBufOutputStream(target)) {
            mapper.writeValue((OutputStream) out, data);
        } catch (Exception ex) {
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
        try (JsonParser p = jsonFactory.createParser(data)) {
            Map<String, Object> map = parseLazyObject(p, lazy ? data : null, null, 0, deduplicateStrings, lazy);
            expectEof(p);
            return map;
        } catch (ParsingException ex) {
            throw ex;
        } catch (Exception ex) {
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
        try {
            if (data.hasArray()) {
                try (JsonParser p =
                        jsonFactory.createParser(data.array(), data.arrayOffset() + data.readerIndex(), readable)) {
                    Map<String, Object> map = parseLazyObject(p, null, null, 0, deduplicateStrings, false);
                    expectEof(p);
                    data.readerIndex(data.writerIndex());
                    return map;
                }
            }
            try (ByteBufInputStream in = new ByteBufInputStream(data);
                    JsonParser p = jsonFactory.createParser((InputStream) in)) {
                Map<String, Object> map = parseLazyObject(p, null, null, 0, deduplicateStrings, false);
                expectEof(p);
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
        try (JsonParser p = jsonFactory.createParser(stream)) {
            Map<String, Object> map = parseLazyObject(p, null, null, 0, deduplicateStrings, false);
            expectEof(p);
            return map;
        } catch (ParsingException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ParsingException(ex);
        }
    }

    @Nonnull
    @Override
    public Map<String, Object> fromJsonMap(@Nonnull Reader reader) {
        Checks.notNull(reader, "Reader");
        try (JsonParser p = jsonFactory.createParser(reader)) {
            Map<String, Object> map = parseLazyObject(p, null, null, 0, false, false);
            expectEof(p);
            return map;
        } catch (ParsingException ex) {
            throw ex;
        } catch (Exception ex) {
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
        try (JsonParser p = jsonFactory.createParser(json)) {
            Map<String, Object> map = parseLazyObject(p, null, lazy ? json : null, 0, deduplicateStrings, lazy);
            expectEof(p);
            return map;
        } catch (ParsingException ex) {
            throw ex;
        } catch (Exception ex) {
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
        try (JsonParser p = jsonFactory.createParser(data)) {
            List<Object> list = parseLazyArray(p, lazy ? data : null, null, 0, deduplicateStrings, lazy);
            expectEof(p);
            return list;
        } catch (ParsingException ex) {
            throw ex;
        } catch (Exception ex) {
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
        try {
            if (data.hasArray()) {
                try (JsonParser p =
                        jsonFactory.createParser(data.array(), data.arrayOffset() + data.readerIndex(), readable)) {
                    List<Object> list = parseLazyArray(p, null, null, 0, deduplicateStrings, false);
                    expectEof(p);
                    data.readerIndex(data.writerIndex());
                    return list;
                }
            }
            try (ByteBufInputStream in = new ByteBufInputStream(data);
                    JsonParser p = jsonFactory.createParser((InputStream) in)) {
                List<Object> list = parseLazyArray(p, null, null, 0, deduplicateStrings, false);
                expectEof(p);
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
        try (JsonParser p = jsonFactory.createParser(stream)) {
            List<Object> list = parseLazyArray(p, null, null, 0, deduplicateStrings, false);
            expectEof(p);
            return list;
        } catch (ParsingException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ParsingException(ex);
        }
    }

    @Nonnull
    @Override
    public List<Object> fromJsonList(@Nonnull Reader reader) {
        Checks.notNull(reader, "Reader");
        try (JsonParser p = jsonFactory.createParser(reader)) {
            List<Object> list = parseLazyArray(p, null, null, 0, false, false);
            expectEof(p);
            return list;
        } catch (ParsingException ex) {
            throw ex;
        } catch (Exception ex) {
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
        try (JsonParser p = jsonFactory.createParser(json)) {
            List<Object> list = parseLazyArray(p, null, lazy ? json : null, 0, deduplicateStrings, lazy);
            expectEof(p);
            return list;
        } catch (ParsingException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ParsingException(ex);
        }
    }

    private void expectEof(JsonParser p) throws IOException {
        if (p.nextToken() != null) {
            throw new ParsingException("Unexpected trailing JSON token: " + p.currentToken());
        }
    }

    private Map<String, Object> parseLazyObject(
            JsonParser p, byte[] utf8, String str, int baseOffset, boolean deduplicateStrings, boolean lazy)
            throws IOException {
        JsonToken first = p.nextToken();
        if (first != JsonToken.START_OBJECT) {
            throw new ParsingException("Expected '{', got " + first);
        }
        Map<String, Object> map = new Object2ObjectOpenHashMap<>(8);
        while (p.nextToken() == JsonToken.FIELD_NAME) {
            String key = p.currentName();
            JsonToken vt = p.nextToken();
            map.put(key, readValue(p, vt, utf8, str, baseOffset, deduplicateStrings, lazy));
        }
        return map;
    }

    private List<Object> parseLazyArray(
            JsonParser p, byte[] utf8, String str, int baseOffset, boolean deduplicateStrings, boolean lazy)
            throws IOException {
        JsonToken first = p.nextToken();
        if (first != JsonToken.START_ARRAY) {
            throw new ParsingException("Expected '[', got " + first);
        }
        List<Object> list = new ObjectArrayList<>(4);
        JsonToken vt;
        while ((vt = p.nextToken()) != JsonToken.END_ARRAY && vt != null) {
            list.add(readValue(p, vt, utf8, str, baseOffset, deduplicateStrings, lazy));
        }
        return list;
    }

    private Object readValue(
            JsonParser p,
            JsonToken vt,
            byte[] utf8,
            String str,
            int baseOffset,
            boolean deduplicateStrings,
            boolean lazy)
            throws IOException {
        if (vt == null) {
            throw new ParsingException("Unexpected EOF in JSON");
        }
        return switch (vt) {
            case VALUE_STRING -> {
                String s = p.getText();
                yield deduplicateStrings ? StringDeduplicator.intern(s) : s;
            }
            case VALUE_NUMBER_INT -> p.getNumberValue();
            case VALUE_NUMBER_FLOAT -> Double.valueOf(p.getDoubleValue());
            case VALUE_TRUE -> true;
            case VALUE_FALSE -> false;
            case VALUE_NULL -> null;
            case START_OBJECT -> readCompositeObject(p, utf8, str, baseOffset, deduplicateStrings, lazy);
            case START_ARRAY -> readCompositeArray(p, utf8, str, baseOffset, deduplicateStrings, lazy);
            default -> throw new ParsingException("Unexpected JSON token: " + vt);
        };
    }

    private Object readCompositeObject(
            JsonParser p, byte[] utf8, String str, int baseOffset, boolean deduplicateStrings, boolean lazy)
            throws IOException {
        if (lazy) {
            int start = (int)
                    (utf8 != null
                            ? p.currentTokenLocation().getByteOffset()
                            : p.currentTokenLocation().getCharOffset());
            p.skipChildren();
            int end = (int)
                    (utf8 != null
                            ? p.currentTokenLocation().getByteOffset()
                            : p.currentTokenLocation().getCharOffset());
            int len = end - start + 1;
            if (len == 2) {
                return new Object2ObjectArrayMap<>();
            }
            if (len >= LAZY_SLICE_MIN_LEN) {
                if (utf8 != null) {
                    return new LazyMap(utf8, baseOffset + start, len, deduplicateStrings, lazyDecoder);
                }
                return new LazyMap(str, baseOffset + start, len, deduplicateStrings, lazyDecoder);
            }
            if (utf8 != null) {
                try (JsonParser sub = jsonFactory.createParser(utf8, baseOffset + start, len)) {
                    return parseLazyObject(sub, utf8, null, baseOffset + start, deduplicateStrings, false);
                }
            }
            try (JsonParser sub = jsonFactory.createParser(new CharSliceReader(str, baseOffset + start, len))) {
                return parseLazyObject(sub, null, null, 0, deduplicateStrings, false);
            }
        }
        Map<String, Object> map = new Object2ObjectOpenHashMap<>(4);
        while (p.nextToken() == JsonToken.FIELD_NAME) {
            String key = p.currentName();
            JsonToken vt = p.nextToken();
            map.put(key, readValue(p, vt, utf8, str, baseOffset, deduplicateStrings, false));
        }
        return map;
    }

    private Object readCompositeArray(
            JsonParser p, byte[] utf8, String str, int baseOffset, boolean deduplicateStrings, boolean lazy)
            throws IOException {
        if (lazy) {
            int start = (int)
                    (utf8 != null
                            ? p.currentTokenLocation().getByteOffset()
                            : p.currentTokenLocation().getCharOffset());
            p.skipChildren();
            int end = (int)
                    (utf8 != null
                            ? p.currentTokenLocation().getByteOffset()
                            : p.currentTokenLocation().getCharOffset());
            int len = end - start + 1;
            if (len == 2) {
                return new ObjectArrayList<>(0);
            }
            if (len >= LAZY_SLICE_MIN_LEN) {
                if (utf8 != null) {
                    return new LazyList(utf8, baseOffset + start, len, deduplicateStrings, lazyDecoder);
                }
                return new LazyList(str, baseOffset + start, len, deduplicateStrings, lazyDecoder);
            }
            if (utf8 != null) {
                try (JsonParser sub = jsonFactory.createParser(utf8, baseOffset + start, len)) {
                    return parseLazyArray(sub, utf8, null, baseOffset + start, deduplicateStrings, false);
                }
            }
            try (JsonParser sub = jsonFactory.createParser(new CharSliceReader(str, baseOffset + start, len))) {
                return parseLazyArray(sub, null, null, 0, deduplicateStrings, false);
            }
        }
        List<Object> list = new ObjectArrayList<>(4);
        JsonToken vt;
        while ((vt = p.nextToken()) != JsonToken.END_ARRAY && vt != null) {
            list.add(readValue(p, vt, utf8, str, baseOffset, deduplicateStrings, false));
        }
        return list;
    }

    @Nonnull
    @Override
    public <T> T fromJson(@Nonnull Class<T> clazz, @Nonnull byte[] data) {
        Checks.notNull(clazz, "Class");
        return fromJson(mapper.constructType(clazz), data);
    }

    @Nonnull
    public <T> T fromJson(@Nonnull JavaType type, @Nonnull byte[] data) {
        Checks.notNull(type, "Type");
        Checks.notNull(data, "Data");
        try {
            return mapper.readerFor(type).readValue(data);
        } catch (Exception ex) {
            throw new ParsingException(ex);
        }
    }

    @Nonnull
    public <T> T fromJson(@Nonnull JavaType type, @Nonnull ByteBuf data) {
        Checks.notNull(type, "Type");
        Checks.notNull(data, "Data");
        if (data.hasArray()) {
            try {
                int len = data.readableBytes();
                T value = mapper.readerFor(type).readValue(data.array(), data.arrayOffset() + data.readerIndex(), len);
                data.readerIndex(data.writerIndex());
                return value;
            } catch (Exception ex) {
                throw new ParsingException(ex);
            }
        }
        try (ByteBufInputStream in = new ByteBufInputStream(data)) {
            return mapper.readerFor(type).readValue((InputStream) in);
        } catch (Exception ex) {
            throw new ParsingException(ex);
        }
    }

    @Nonnull
    public <T> T fromJson(@Nonnull JavaType type, @Nonnull InputStream data) {
        Checks.notNull(type, "Type");
        Checks.notNull(data, "Data");
        try {
            return mapper.readerFor(type).readValue(data);
        } catch (Exception ex) {
            throw new ParsingException(ex);
        }
    }

    @Nonnull
    public <T> T fromJson(@Nonnull JavaType type, @Nonnull Reader data) {
        Checks.notNull(type, "Type");
        Checks.notNull(data, "Data");
        try {
            return mapper.readerFor(type).readValue(data);
        } catch (Exception ex) {
            throw new ParsingException(ex);
        }
    }

    @Nonnull
    public <T> T fromJson(@Nonnull JavaType type, @Nonnull String data) {
        Checks.notNull(type, "Type");
        Checks.notNull(data, "Data");
        try {
            return mapper.readerFor(type).readValue(data);
        } catch (Exception ex) {
            throw new ParsingException(ex);
        }
    }

    @Nonnull
    @Override
    public String toShallowJsonString(@Nonnull Object object) {
        Checks.notNull(object, "Object");
        try {
            Object normalized = object;
            if (normalized instanceof SerializableData data) {
                normalized = data.toData().toMap();
            } else if (normalized instanceof SerializableArray array) {
                normalized = array.toDataArray().toList();
            }
            JsonNode root = mapper.valueToTree(normalized);
            JsonNode shallowRoot = pruneOneLevel(root);
            return shallowWriter.writeValueAsString(shallowRoot);
        } catch (Exception ex) {
            throw new ParsingException(ex);
        }
    }

    private JsonNode pruneOneLevel(JsonNode n) {
        if (n.isObject()) {
            ObjectNode out = mapper.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = n.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> e = fields.next();
                JsonNode v = e.getValue();
                if (v.isValueNode()) {
                    out.set(e.getKey(), v);
                } else if (v.isObject()) {
                    out.put(e.getKey(), TRUNCATED_OBJECT);
                } else if (v.isArray()) {
                    out.put(e.getKey(), TRUNCATED_ARRAY);
                }
            }
            return out;
        } else if (n.isArray()) {
            ArrayNode out = mapper.createArrayNode();
            Iterator<JsonNode> elements = n.elements();
            while (elements.hasNext()) {
                JsonNode v = elements.next();
                if (v.isValueNode()) {
                    out.add(v);
                } else if (v.isObject()) {
                    out.add(TRUNCATED_OBJECT);
                } else if (v.isArray()) {
                    out.add(TRUNCATED_ARRAY);
                }
            }
            return out;
        }
        return n;
    }
}
