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

package net.dv8tion.jda.test.util;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.bytes.ByteArrayList;
import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.Object2ObjectArrayMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.exceptions.ParsingException;
import net.dv8tion.jda.api.sharding.DefaultShardManagerBuilder;
import net.dv8tion.jda.api.utils.FileUpload;
import net.dv8tion.jda.api.utils.JsonEngineType;
import net.dv8tion.jda.api.utils.MediaType;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.api.utils.data.etf.ExTermDecoder;
import net.dv8tion.jda.api.utils.data.etf.ExTermEncoder;
import net.dv8tion.jda.internal.utils.SerializationUtil;
import net.dv8tion.jda.internal.utils.config.SessionConfig;
import net.dv8tion.jda.internal.utils.config.flags.ConfigFlag;
import net.dv8tion.jda.internal.utils.json.*;
import net.dv8tion.jda.internal.utils.requestbody.MultipartBody;
import net.dv8tion.jda.test.TestHelper;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.Deflater;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DataObjectOptimizationTest {
    @Test
    void testDataObjectAccessorsAndCoercions() {
        DataObject obj = DataObject.empty()
                .put("str", "hello")
                .put("numStr", "123456789012345678")
                .put("intVal", 42)
                .put("longVal", 9876543210L)
                .put("doubleVal", 3.14159)
                .put("doubleStr", "2.71828")
                .put("boolVal", true)
                .put("boolStr", "true")
                .put("timeStr", "2026-08-22T21:00:00.000Z")
                .put("nestedObj", DataObject.empty().put("subKey", "subVal"))
                .put("nestedArr", DataArray.empty().add("item1").add("item2"));

        // Strings
        assertThat(obj.getString("str")).isEqualTo("hello");
        assertThat(obj.getString("intVal")).isEqualTo("42");
        assertThat(obj.getString("missing", "def")).isEqualTo("def");

        // Longs & Snowflakes
        assertThat(obj.getLong("numStr")).isEqualTo(123456789012345678L);
        assertThat(obj.getUnsignedLong("numStr")).isEqualTo(123456789012345678L);
        assertThat(obj.getLong("longVal")).isEqualTo(9876543210L);
        assertThat(obj.getLong("intVal")).isEqualTo(42L);
        assertThat(obj.getLong("missing", 999L)).isEqualTo(999L);
        assertThat(obj.getUnsignedLong("missing", 999L)).isEqualTo(999L);

        // Integers
        assertThat(obj.getInt("intVal")).isEqualTo(42);
        assertThat(obj.getInt("missing", 100)).isEqualTo(100);
        assertThat(obj.getUnsignedInt("missing", 100)).isEqualTo(100);
        assertThatThrownBy(() -> obj.getInt("numStr", 0)).isInstanceOf(NumberFormatException.class);

        // Doubles
        assertThat(obj.getDouble("doubleVal")).isEqualTo(3.14159);
        assertThat(obj.getDouble("doubleStr")).isEqualTo(2.71828);
        assertThat(obj.getDouble("intVal")).isEqualTo(42.0);
        assertThat(obj.getDouble("missing", 1.23)).isEqualTo(1.23);

        // Booleans
        assertThat(obj.getBoolean("boolVal")).isTrue();
        assertThat(obj.getBoolean("boolStr")).isTrue();
        assertThat(obj.getBoolean("missing", false)).isFalse();
        assertThat(obj.getBoolean("missing", true)).isTrue();

        // Timestamps
        assertThat(obj.getOffsetDateTime("timeStr"))
                .isEqualTo(OffsetDateTime.of(2026, 8, 22, 21, 0, 0, 0, ZoneOffset.UTC));
        assertThat(obj.getOffsetDateTime("missing", null)).isNull();

        // Nested Objects & Arrays
        assertThat(obj.getObject("nestedObj").getString("subKey")).isEqualTo("subVal");
        assertThat(obj.optObject("nestedObj")).isPresent();
        assertThat(obj.optObject("missing")).isEmpty();

        assertThat(obj.getArray("nestedArr").getString(0)).isEqualTo("item1");
        assertThat(obj.optArray("nestedArr")).isPresent();
        assertThat(obj.optArray("missing")).isEmpty();

        // Errors
        assertThatThrownBy(() -> obj.getObject("missing")).isInstanceOf(ParsingException.class);
        assertThatThrownBy(() -> obj.getArray("missing")).isInstanceOf(ParsingException.class);
        assertThatThrownBy(() -> obj.getString("missing")).isInstanceOf(ParsingException.class);
        assertThatThrownBy(() -> obj.getLong("missing")).isInstanceOf(ParsingException.class);
        assertThatThrownBy(() -> obj.getInt("missing")).isInstanceOf(ParsingException.class);
        assertThatThrownBy(() -> obj.getDouble("missing")).isInstanceOf(ParsingException.class);
        assertThatThrownBy(() -> obj.getOffsetDateTime("missing")).isInstanceOf(ParsingException.class);
    }

    @Test
    void testDataArrayAccessorsAndCoercions() {
        DataArray arr = DataArray.empty()
                .add("hello")
                .add("123456789012345678")
                .add(42)
                .add(9876543210L)
                .add(3.14159)
                .add(true)
                .add("2026-08-22T21:00:00.000Z")
                .add(DataObject.empty().put("key", "val"))
                .add(DataArray.empty().add("sub"));

        assertThat(arr.getString(0)).isEqualTo("hello");
        assertThat(arr.getLong(1)).isEqualTo(123456789012345678L);
        assertThat(arr.getUnsignedLong(1)).isEqualTo(123456789012345678L);
        assertThat(arr.getInt(2)).isEqualTo(42);
        assertThat(arr.getLong(3)).isEqualTo(9876543210L);
        assertThat(arr.getDouble(4)).isEqualTo(3.14159);
        assertThat(arr.getBoolean(5)).isTrue();
        assertThat(arr.getOffsetDateTime(6)).isEqualTo(OffsetDateTime.of(2026, 8, 22, 21, 0, 0, 0, ZoneOffset.UTC));

        assertThat(arr.getObject(7).getString("key")).isEqualTo("val");
        assertThat(arr.optObject(7)).isPresent();
        assertThat(arr.optObject(99)).isEmpty();

        assertThat(arr.getArray(8).getString(0)).isEqualTo("sub");
        assertThat(arr.optArray(8)).isPresent();
        assertThat(arr.optArray(99)).isEmpty();

        // Defaults
        assertThat(arr.getString(99, "fallback")).isEqualTo("fallback");
        assertThat(arr.getLong(99, 123L)).isEqualTo(123L);
        assertThat(arr.getUnsignedLong(99, 123L)).isEqualTo(123L);
        assertThat(arr.getInt(99, 456)).isEqualTo(456);
        assertThat(arr.getUnsignedInt(99, 456)).isEqualTo(456);
        assertThat(arr.getDouble(99, 7.89)).isEqualTo(7.89);
        assertThat(arr.getBoolean(99, true)).isTrue();
        assertThat(arr.getOffsetDateTime(99, null)).isNull();
    }

    @Test
    void testDirectByteBufJsonParsing() {
        String json = "{\"user_id\":\"987654321\",\"count\":5,\"enabled\":true}";
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);

        // Direct buffer without backing array
        ByteBuf directBuf = Unpooled.directBuffer(bytes.length);
        try {
            directBuf.writeBytes(bytes);
            assertThat(directBuf.hasArray()).isFalse();

            Map<String, Object> map = SerializationUtil.fromJson(SerializationUtil.getMapType(), directBuf);
            assertThat(map).containsEntry("user_id", "987654321");
            assertThat(map).containsEntry("count", 5);
            assertThat(map).containsEntry("enabled", true);
        } finally {
            directBuf.release();
        }
    }

    @Test
    void testEtfByteBufAndByteBuffer() {
        DataObject original = DataObject.empty()
                .put("id", "123456789")
                .put("name", "test-guild")
                .put("count", 10);

        byte[] etfBytes = original.toETF();

        // Test fromETF(byte[])
        DataObject fromBytes = DataObject.fromETF(etfBytes);
        assertThat(fromBytes.getString("id")).isEqualTo("123456789");
        assertThat(fromBytes.getString("name")).isEqualTo("test-guild");
        assertThat(fromBytes.getInt("count")).isEqualTo(10);

        // Test fromETF(ByteBuffer)
        DataObject fromByteBuffer = DataObject.fromETF(ByteBuffer.wrap(etfBytes));
        assertThat(fromByteBuffer.getString("id")).isEqualTo("123456789");
        assertThat(fromByteBuffer.getString("name")).isEqualTo("test-guild");

        // Test fromETF(ByteBuf)
        ByteBuf directEtf = Unpooled.directBuffer(etfBytes.length);
        try {
            directEtf.writeBytes(etfBytes);
            DataObject fromByteBuf = DataObject.fromETF(directEtf);
            assertThat(fromByteBuf.getString("id")).isEqualTo("123456789");
            assertThat(fromByteBuf.getString("name")).isEqualTo("test-guild");
            assertThat(fromByteBuf.getInt("count")).isEqualTo(10);
        } finally {
            directEtf.release();
        }

        // Test DataArray fromETF
        DataArray arr = DataArray.empty().add("val1").add("val2");
        byte[] arrEtfBytes = arr.toETF();

        DataArray fromArrBytes = DataArray.fromETF(arrEtfBytes);
        assertThat(fromArrBytes.getString(0)).isEqualTo("val1");

        DataArray fromArrBuffer = DataArray.fromETF(ByteBuffer.wrap(arrEtfBytes));
        assertThat(fromArrBuffer.getString(1)).isEqualTo("val2");

        ByteBuf directArrEtf = Unpooled.directBuffer(arrEtfBytes.length);
        try {
            directArrEtf.writeBytes(arrEtfBytes);
            DataArray fromArrByteBuf = DataArray.fromETF(directArrEtf);
            assertThat(fromArrByteBuf.getString(0)).isEqualTo("val1");
            assertThat(fromArrByteBuf.getString(1)).isEqualTo("val2");
        } finally {
            directArrEtf.release();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void testExTermDecoderAndEncoderDirectByteBuf() {
        // Test direct ByteBuf encoding with ExTermEncoder
        ByteBuf buf = Unpooled.buffer();
        try {
            buf.writeByte(131);
            Map<String, Object> data = new HashMap<>();
            data.put("snowflake", 123456789012345678L);
            data.put("name", "antigravity");
            data.put("flag", true);
            data.put("nilValue", null);
            data.put("score", 99.5);
            data.put("intArr", new int[] {1, 2, 3});
            data.put("longArr", new long[] {100L, 200L});

            ExTermEncoder.pack(buf, data);

            // Test decoding directly with ExTermDecoder
            Map<String, Object> decoded = ExTermDecoder.unpackMap(buf);
            assertThat(decoded).containsEntry("snowflake", 123456789012345678L);
            assertThat(decoded).containsEntry("name", "antigravity");
            assertThat(decoded).containsEntry("flag", true);
            assertThat(decoded).containsEntry("nilValue", null);
            assertThat(decoded).containsEntry("score", 99.5);
            assertThat((List<Object>) decoded.get("intArr")).containsExactly(1, 2, 3);
            assertThat((List<Object>) decoded.get("longArr")).containsExactly(100, 200);
        } finally {
            buf.release();
        }
    }

    @Test
    void testSerializationUtilWriteJsonDirectByteBuf() {
        ByteBuf buf = Unpooled.buffer();
        try {
            Map<String, Object> data = new HashMap<>();
            data.put("op", 2);
            data.put("token", "secret_token");
            data.put("compress", true);

            SerializationUtil.writeJson(buf, data);

            // Read directly via DataObject.fromJson(buf)
            DataObject obj = DataObject.fromJson(buf);
            assertThat(obj.getInt("op")).isEqualTo(2);
            assertThat(obj.getString("token")).isEqualTo("secret_token");
            assertThat(obj.getBoolean("compress")).isTrue();
        } finally {
            buf.release();
        }
    }

    @Test
    void testExTermEncoderPackReturnsByteBuf() {
        Map<String, Object> data = new HashMap<>();
        data.put("key", "value");
        ByteBuf packed = ExTermEncoder.pack(data);
        try {
            assertThat(packed).isNotNull();
            assertThat(packed.readableBytes()).isGreaterThan(0);
            Map<String, Object> unpacked = ExTermDecoder.unpackMap(packed);
            assertThat(unpacked).containsEntry("key", "value");
        } finally {
            packed.release();
        }
    }

    @Test
    void testStringDeduplicationInJsonAndEtf() {
        String dynVal = "dyn_val_" + System.nanoTime();
        String json1 = "{\"guild_id\": \"" + dynVal + "\", \"status\": \"online\"}";
        String json2 = "{\"guild_id\": \"" + dynVal + "\", \"status\": \"online\"}";

        // Test JSON string deduplication enabled
        DataObject obj1 = DataObject.fromJson(json1, true);
        DataObject obj2 = DataObject.fromJson(json2, true);
        assertThat(obj1.getString("guild_id")).isSameAs(obj2.getString("guild_id"));

        // Test nested JSON keys and values
        String nestedJson1 = "{\"t\": \"PRESENCE_UPDATE\", \"d\": {\"user\": {\"id\": \"" + dynVal
                + "\"}, \"status\": \"dnd\", \"activities\": [\"" + dynVal + "\"]}}";
        String nestedJson2 = "{\"t\": \"PRESENCE_UPDATE\", \"d\": {\"user\": {\"id\": \"" + dynVal
                + "\"}, \"status\": \"dnd\", \"activities\": [\"" + dynVal + "\"]}}";
        DataObject nested1 = DataObject.fromJson(nestedJson1, true);
        DataObject nested2 = DataObject.fromJson(nestedJson2, true);
        assertThat(nested1.getObject("d").getObject("user").getString("id"))
                .isSameAs(nested2.getObject("d").getObject("user").getString("id"));
        assertThat(nested1.getObject("d").getString("status"))
                .isSameAs(nested2.getObject("d").getString("status"));
        assertThat(nested1.getObject("d").getArray("activities").getString(0))
                .isSameAs(nested2.getObject("d").getArray("activities").getString(0));

        // Test JSON string deduplication disabled
        DataObject nonDedup1 = DataObject.fromJson(json1, false);
        DataObject nonDedup2 = DataObject.fromJson(json2, false);
        assertThat(nonDedup1.getString("guild_id")).isNotSameAs(nonDedup2.getString("guild_id"));

        // Test ETF string deduplication enabled
        String dynRole = "role_" + System.nanoTime();
        Map<String, Object> map1 = new HashMap<>();
        map1.put("role_id", dynRole);
        Map<String, Object> map2 = new HashMap<>();
        map2.put("role_id", dynRole);

        ByteBuf etfBuf1 = ExTermEncoder.pack(map1);
        ByteBuf etfBuf2 = ExTermEncoder.pack(map2);
        try {
            Map<String, Object> etf1 = ExTermDecoder.unpackMap(etfBuf1, true);
            Map<String, Object> etf2 = ExTermDecoder.unpackMap(etfBuf2, true);
            assertThat((String) etf1.get("role_id")).isSameAs((String) etf2.get("role_id"));
        } finally {
            etfBuf1.release();
            etfBuf2.release();
        }

        // Test ETF string deduplication disabled
        ByteBuf etfPlain1 = ExTermEncoder.pack(map1);
        ByteBuf etfPlain2 = ExTermEncoder.pack(map2);
        try {
            Map<String, Object> etf1 = ExTermDecoder.unpackMap(etfPlain1, false);
            Map<String, Object> etf2 = ExTermDecoder.unpackMap(etfPlain2, false);
            assertThat((String) etf1.get("role_id")).isNotSameAs((String) etf2.get("role_id"));
        } finally {
            etfPlain1.release();
            etfPlain2.release();
        }
    }

    private static byte[] packToBytes(Object value) {
        ByteBuf buf = ExTermEncoder.pack(value);
        try {
            byte[] out = new byte[buf.readableBytes()];
            buf.readBytes(out);
            return out;
        } finally {
            buf.release();
        }
    }

    private static byte[] wrapCompressedEtf(byte[] fullEtfWithVersion) {
        // Strip leading version byte 131 (index 0) and deflate inner term
        int rawLen = fullEtfWithVersion.length - 1;
        Deflater deflater = new Deflater();
        try {
            deflater.setInput(fullEtfWithVersion, 1, rawLen);
            deflater.finish();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            baos.write(131);
            baos.write(80); // COMPRESSED
            baos.write((rawLen >>> 24) & 0xFF);
            baos.write((rawLen >>> 16) & 0xFF);
            baos.write((rawLen >>> 8) & 0xFF);
            baos.write(rawLen & 0xFF);
            byte[] tmp = new byte[256];
            while (!deflater.finished()) {
                int n = deflater.deflate(tmp);
                baos.write(tmp, 0, n);
            }
            return baos.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static JsonEngineType resolveEngineType() {
        return switch (SerializationUtil.getEngine().getName()) {
            case "Fastjson 2.x" -> JsonEngineType.FASTJSON2;
            case "Jackson 3.x" -> JsonEngineType.JACKSON3;
            case "Jackson 2.x" -> JsonEngineType.JACKSON2;
            default -> JsonEngineType.BUILTIN;
        };
    }

    @Test
    void testLazyJsonAndEtfSemanticsAcrossAllEngines() {
        DataObject largeNested = DataObject.empty()
                .put("op", 0)
                .put("t", "GUILD_CREATE")
                .put(
                        "d",
                        DataObject.empty()
                                .put("id", "987654321098765432")
                                .put("padding", "x".repeat(300))
                                .put(
                                        "items",
                                        DataArray.empty()
                                                .add(DataObject.empty().put("k", "dyn_" + System.nanoTime()))
                                                .add(DataObject.empty().put("k", "second"))));

        byte[] etfBytes = largeNested.toETF();
        byte[] jsonBytes = largeNested.toJson();
        String jsonStr = new String(jsonBytes, StandardCharsets.UTF_8);

        // ETF lazy round-trip + mutation + equals across byte[], ByteBuffer, ByteBuf
        DataObject fromEtfArr = DataObject.fromETF(etfBytes, true, true);
        assertThat(fromEtfArr.getInt("op")).isEqualTo(0);
        assertThat(fromEtfArr.getString("t")).isEqualTo("GUILD_CREATE");
        assertThat(fromEtfArr.getObject("d").getString("id")).isEqualTo("987654321098765432");
        assertThat(fromEtfArr.getObject("d").getArray("items").getObject(1).getString("k"))
                .isEqualTo("second");
        assertThat(fromEtfArr).isEqualTo(largeNested);
        assertThat(fromEtfArr.toPrettyString()).isEqualTo(largeNested.toPrettyString());

        ByteBuf etfBuf = Unpooled.directBuffer(etfBytes.length).writeBytes(etfBytes);
        DataObject fromEtfBuf = DataObject.fromETF(etfBuf, true, true);
        etfBuf.release(); // Must remain valid after ByteBuf release!
        assertThat(fromEtfBuf.getObject("d").getString("id")).isEqualTo("987654321098765432");
        fromEtfBuf.getObject("d").put("extra", 123);
        assertThat(fromEtfBuf.getObject("d").getInt("extra")).isEqualTo(123);

        // JSON lazy round-trip + malformed nested validation across all 3 engines
        JsonEngineType previous = resolveEngineType();
        try {
            for (JsonEngineType type : JsonEngineType.values()) {
                SerializationUtil.setEngine(type);

                DataObject fromStr1 = DataObject.fromJson(jsonStr, true, true);
                DataObject fromStr2 = DataObject.fromJson(jsonStr, true, true);
                assertThat(fromStr1.getObject("d")
                                .getArray("items")
                                .getObject(0)
                                .getString("k"))
                        .isSameAs(fromStr2.getObject("d")
                                .getArray("items")
                                .getObject(0)
                                .getString("k"));
                assertThat(fromStr1).isEqualTo(largeNested);

                ByteBuf directJson = Unpooled.directBuffer(jsonBytes.length).writeBytes(jsonBytes);
                DataObject fromDirectBuf = DataObject.fromJson(directJson, true, true);
                directJson.release(); // Must remain valid after ByteBuf release!
                assertThat(fromDirectBuf.getObject("d").getString("id")).isEqualTo("987654321098765432");
                assertThat(DataObject.fromJson(Unpooled.wrappedBuffer(fromDirectBuf.toJson()))
                                .getObject("d")
                                .getString("id"))
                        .isEqualTo("987654321098765432");

                String brokenNested = "{\"op\":0,\"d\":{\"broken\": , \"pad\":\"" + "y".repeat(300) + "\"}}";
                assertThatThrownBy(() -> DataObject.fromJson(brokenNested, true, true))
                        .isInstanceOf(ParsingException.class);
            }
        } finally {
            SerializationUtil.setEngine(previous);
        }
    }

    @Test
    void testLazyParsingToggleForJsonEtfAndBuilders() {
        DataObject sample = DataObject.empty()
                .put("op", 0)
                .put("d", DataObject.empty().put("id", "123").put("pad", "x".repeat(300)))
                .put("arr", DataArray.empty().add("y".repeat(300)));
        byte[] etfBytes = sample.toETF();
        byte[] jsonBytes = sample.toJson();
        String jsonStr = new String(jsonBytes, StandardCharsets.UTF_8);

        // Builder configuration defaults (false) & toggles
        assertThat(DataObject.isLazyParsing()).isFalse();
        assertThat(DataObject.fromETF(etfBytes).toMap().get("d")).isNotInstanceOf(LazyMap.class);
        assertThat(DataObject.fromJson(jsonStr).toMap().get("d")).isNotInstanceOf(LazyMap.class);
        JDABuilder.createDefault("token").setLazyParsing(true).setLazyParsing(false);
        DefaultShardManagerBuilder.createDefault("token").setLazyParsing(true).setLazyParsing(false);

        // Per-call ETF toggle: lazy=true vs lazy=false
        DataObject lazyEtf = DataObject.fromETF(etfBytes, true, true);
        assertThat(lazyEtf.toMap().get("d")).isInstanceOf(LazyMap.class);
        assertThat(lazyEtf.toMap().get("arr")).isInstanceOf(LazyList.class);

        DataObject eagerEtf = DataObject.fromETF(etfBytes, true, false);
        assertThat(eagerEtf.toMap().get("d")).isNotInstanceOf(LazyMap.class);
        assertThat(eagerEtf.toMap().get("arr")).isNotInstanceOf(LazyList.class);
        assertThat(eagerEtf).isEqualTo(sample);

        // Global toggle
        try {
            DataObject.setLazyParsing(true);
            assertThat(DataObject.isLazyParsing()).isTrue();

            DataObject globalLazyEtf = DataObject.fromETF(etfBytes);
            assertThat(globalLazyEtf.toMap().get("d")).isInstanceOf(LazyMap.class);

            DataObject globalLazyJson = DataObject.fromJson(jsonStr);
            assertThat(globalLazyJson.toMap().get("d")).isInstanceOf(LazyMap.class);
        } finally {
            DataObject.setLazyParsing(false);
        }

        // Per-call JSON toggle across BuiltinJsonEngine, Fastjson2, Jackson3, Jackson2
        JsonEngineType previous = resolveEngineType();
        try {
            for (JsonEngineType type : JsonEngineType.values()) {
                SerializationUtil.setEngine(type);

                DataObject lazyJson = DataObject.fromJson(jsonStr, true, true);
                assertThat(lazyJson.toMap().get("d")).isInstanceOf(LazyMap.class);
                assertThat(lazyJson.toMap().get("arr")).isInstanceOf(LazyList.class);

                DataObject eagerJson = DataObject.fromJson(jsonStr, true, false);
                assertThat(eagerJson.toMap().get("d")).isNotInstanceOf(LazyMap.class);
                assertThat(eagerJson.toMap().get("arr")).isNotInstanceOf(LazyList.class);
                assertThat(eagerJson).isEqualTo(sample);

                ByteBuf eagerBuf = Unpooled.wrappedBuffer(jsonBytes);
                DataObject eagerFromBuf = DataObject.fromJson(eagerBuf, true, false);
                assertThat(eagerFromBuf.toMap().get("d")).isNotInstanceOf(LazyMap.class);
            }
        } finally {
            SerializationUtil.setEngine(previous);
        }
    }

    @Test
    void testJvmStringDeduplicationFlagDisablesJdaDeduplicationAndLogs() {
        String json = "{\"channel_name\":\"dedup_test_value_1234\"}";
        DataObject sample = DataObject.empty().put("channel_name", "dedup_test_value_1234");
        ByteBuf etfBuf = ExTermEncoder.pack(sample.toMap());
        byte[] etfBytes = new byte[etfBuf.readableBytes()];
        etfBuf.readBytes(etfBytes);
        etfBuf.release();
        ByteBuffer etf = ByteBuffer.wrap(etfBytes);

        try {
            // 1. With JVM -XX:+UseStringDeduplication disabled, explicit opt-in deduplicates strings and emits no
            // warning
            StringDeduplicator.setJvmStringDeduplicationOverrideForTests(false);
            List<String> noFlagLogs = TestHelper.captureLogging(() -> {
                DataObject a = DataObject.fromJson(json, true);
                DataObject b = DataObject.fromJson(json, true);
                assertThat(a.getString("channel_name")).isSameAs(b.getString("channel_name"));

                Map<String, Object> m1 = ExTermDecoder.unpackMap(etf.duplicate(), true);
                Map<String, Object> m2 = ExTermDecoder.unpackMap(etf.duplicate(), true);
                assertThat(m1.get("channel_name")).isSameAs(m2.get("channel_name"));
            });
            assertThat(noFlagLogs).noneMatch(msg -> msg.contains("UseStringDeduplication"));

            // 2. With JVM -XX:+UseStringDeduplication enabled:
            //    - JDABuilder & DefaultShardManagerBuilder warn and keep the flag disabled
            //    - SessionConfig strips STRING_DEDUPLICATION and warns once
            //    - Explicit DataObject / ExTermDecoder calls warn once and do NOT deduplicate
            StringDeduplicator.setJvmStringDeduplicationOverrideForTests(true);

            List<String> builderLogs = TestHelper.captureLogging(() -> {
                JDABuilder.createDefault("token").setStringDeduplication(true);
                DefaultShardManagerBuilder.createDefault("token").setStringDeduplication(true);
            });
            assertThat(builderLogs)
                    .filteredOn(msg -> msg.contains("-XX:+UseStringDeduplication"))
                    .hasSize(2);

            List<String> sessionLogs = TestHelper.captureLogging(() -> {
                SessionConfig cfg =
                        new SessionConfig(null, null, EnumSet.of(ConfigFlag.STRING_DEDUPLICATION), 900, 250);
                assertThat(cfg.isStringDeduplication()).isFalse();
            });
            assertThat(sessionLogs).anyMatch(msg -> msg.contains("-XX:+UseStringDeduplication"));

            StringDeduplicator.setJvmStringDeduplicationOverrideForTests(true);
            List<String> jsonLogs = TestHelper.captureLogging(() -> {
                DataObject a = DataObject.fromJson(json, true);
                DataObject b = DataObject.fromJson(json, true);
                assertThat(a.getString("channel_name")).isNotSameAs(b.getString("channel_name"));
            });
            assertThat(jsonLogs)
                    .filteredOn(msg -> msg.contains("-XX:+UseStringDeduplication"))
                    .hasSize(1);

            StringDeduplicator.setJvmStringDeduplicationOverrideForTests(true);
            List<String> etfLogs = TestHelper.captureLogging(() -> {
                Map<String, Object> m1 = ExTermDecoder.unpackMap(etf.duplicate(), true);
                Map<String, Object> m2 = ExTermDecoder.unpackMap(etf.duplicate(), true);
                assertThat(m1.get("channel_name")).isNotSameAs(m2.get("channel_name"));
            });
            assertThat(etfLogs)
                    .filteredOn(msg -> msg.contains("-XX:+UseStringDeduplication"))
                    .hasSize(1);

            // 3. Even when JVM -XX:+UseStringDeduplication disables JDA value deduplication,
            //    ExTermDecoder's always-on atom cache still deduplicates Discord ETF atom keys
            byte[] keyBytes = "channel_name".getBytes(StandardCharsets.UTF_8);
            byte[] valBytes = "dedup_test_value_1234".getBytes(StandardCharsets.UTF_8);
            ByteBuf rawAtomMap = Unpooled.buffer();
            try {
                rawAtomMap.writeByte(131); // ETF version
                rawAtomMap.writeByte(116); // MAP_EXT
                rawAtomMap.writeInt(1); // arity = 1
                rawAtomMap.writeByte(119); // SMALL_ATOM_UTF8_EXT
                rawAtomMap.writeByte(keyBytes.length);
                rawAtomMap.writeBytes(keyBytes);
                rawAtomMap.writeByte(109); // BINARY_EXT
                rawAtomMap.writeInt(valBytes.length);
                rawAtomMap.writeBytes(valBytes);

                Map<String, Object> atomMap1 = ExTermDecoder.unpackMap(rawAtomMap.duplicate(), true);
                Map<String, Object> atomMap2 = ExTermDecoder.unpackMap(rawAtomMap.duplicate(), true);
                String k1 = atomMap1.keySet().iterator().next();
                String k2 = atomMap2.keySet().iterator().next();
                assertThat(k1).isSameAs(k2);
                assertThat((String) atomMap1.get(k1)).isNotSameAs((String) atomMap2.get(k2));
            } finally {
                rawAtomMap.release();
            }
        } finally {
            StringDeduplicator.setJvmStringDeduplicationOverrideForTests(null);
        }
    }

    @Test
    void testStringDeduplicatorDistinguishesUtf8AndIso88591() {
        StringDeduplicator.setJvmStringDeduplicationOverrideForTests(false);
        try {
            byte[] raw = new byte[] {(byte) 0xC3, (byte) 0xA9};
            String utf8 = StringDeduplicator.intern(raw, 0, raw.length, StandardCharsets.UTF_8);
            String latin1 = StringDeduplicator.intern(raw, 0, raw.length, StandardCharsets.ISO_8859_1);
            assertThat(utf8).isEqualTo("\u00e9");
            assertThat(latin1).isEqualTo("\u00c3\u00a9");
            assertThat(StringDeduplicator.intern(raw, 0, raw.length, StandardCharsets.UTF_8))
                    .isSameAs(utf8);
            assertThat(StringDeduplicator.intern(raw, 0, raw.length, StandardCharsets.ISO_8859_1))
                    .isSameAs(latin1);
        } finally {
            StringDeduplicator.setJvmStringDeduplicationOverrideForTests(null);
        }
    }

    @Test
    void testLazyCollectionsDirectDelegationsAndRawStringRoundTrip() {
        String padding = "x".repeat(260);
        String json = "{\"nested\":{\"k1\":\"v1\",\"pad\":\"" + padding + "\"},"
                + "\"arr\":[\"b\",\"a\",\"c\",\"" + padding + "\"],"
                + "\"extra\":{\"a\":1,\"b\":2,\"pad\":\"" + padding + "\"}}";

        DataObject obj = DataObject.fromJson(json, false, true);
        Map<String, Object> rootMap = obj.toMap();
        assertThat(rootMap.get("nested")).isInstanceOf(LazyMap.class);
        assertThat(rootMap.get("arr")).isInstanceOf(LazyList.class);

        // Unparsed String-backed LazyMap & LazyList re-serialize directly via rawString()
        byte[] serialized = obj.toJson();
        DataObject reparsed = DataObject.fromJson(new String(serialized, StandardCharsets.UTF_8));
        assertThat(reparsed.getObject("nested").getString("k1")).isEqualTo("v1");
        assertThat(reparsed.getArray("arr").getString(1)).isEqualTo("a");

        // Direct Map delegations on LazyMap
        @SuppressWarnings("unchecked")
        LazyMap nested = (LazyMap) rootMap.get("nested");
        assertThat(nested.getOrDefault("missing", "fallback")).isEqualTo("fallback");
        assertThat(nested.putIfAbsent("k1", "other")).isEqualTo("v1");
        assertThat(nested.putIfAbsent("k2", "v2")).isNull();
        assertThat(nested.computeIfAbsent("k3", k -> "computed")).isEqualTo("computed");
        assertThat(nested.replace("k2", "v2_replaced")).isEqualTo("v2");
        assertThat(nested.merge("k3", "_merged", (oldVal, newVal) -> String.valueOf(oldVal) + newVal))
                .isEqualTo("computed_merged");
        assertThat(nested.get("k3")).isEqualTo("computed_merged");

        // Direct List delegations on LazyList
        @SuppressWarnings("unchecked")
        LazyList arr = (LazyList) rootMap.get("arr");
        assertThat(arr.subList(0, 2)).containsExactly("b", "a");
        arr.addAll(0, List.of("z"));
        assertThat(arr.get(0)).isEqualTo("z");
        arr.replaceAll(v -> v instanceof String s ? s.toUpperCase(java.util.Locale.ROOT) : v);
        arr.sort((a, b) -> String.valueOf(a).compareTo(String.valueOf(b)));
        assertThat(arr.get(0)).isEqualTo("A");
    }

    @Test
    void testExTermDecoderDirectByteBufAtomAndBinaryDecoding() {
        Map<String, Object> source = new HashMap<>();
        String longUtf8 = "za\u017c\u00f3\u0142\u0107_" + "x".repeat(280);
        source.put("short_key", "short_val");
        source.put("long_utf8_key_exceeding_scratch", longUtf8);

        ByteBuf packedHeap = ExTermEncoder.pack(source);
        ByteBuf direct = Unpooled.directBuffer(packedHeap.readableBytes());
        try {
            direct.writeBytes(packedHeap, packedHeap.readerIndex(), packedHeap.readableBytes());
            Map<String, Object> decoded = ExTermDecoder.unpackMap(direct, false, false);
            assertThat(decoded).containsEntry("short_key", "short_val");
            assertThat(decoded).containsEntry("long_utf8_key_exceeding_scratch", longUtf8);
        } finally {
            direct.release();
            packedHeap.release();
        }
    }

    @Test
    void testBuiltinJsonKeyCacheAndFastParsers() {
        // Key cache shares identical key Strings even when value deduplication is disabled
        String json1 = "{\"cached_field_key\":\"val_" + System.nanoTime() + "\",\"nested\":{\"id\":\"1\"}}";
        String json2 = "{\"cached_field_key\":\"val_" + System.nanoTime() + "\",\"nested\":{\"id\":\"1\"}}";
        DataObject o1 = DataObject.fromJson(json1, false);
        DataObject o2 = DataObject.fromJson(json2, false);
        String k1 = o1.toMap().keySet().stream()
                .filter("cached_field_key"::equals)
                .findFirst()
                .orElseThrow();
        String k2 = o2.toMap().keySet().stream()
                .filter("cached_field_key"::equals)
                .findFirst()
                .orElseThrow();
        assertThat(k1).isEqualTo("cached_field_key").isSameAs(k2);
        assertThat(o1.getString("cached_field_key")).isNotSameAs(o2.getString("cached_field_key"));

        // Direct ByteBuf path with key cache + ASCII US_ASCII dedup fix
        byte[] bytes = json1.getBytes(StandardCharsets.UTF_8);
        ByteBuf direct = Unpooled.directBuffer(bytes.length).writeBytes(bytes);
        try {
            DataObject fromDirect = DataObject.fromJson(direct, true);
            String dk = fromDirect.toMap().keySet().stream()
                    .filter("cached_field_key"::equals)
                    .findFirst()
                    .orElseThrow();
            assertThat(dk).isSameAs(k1);
        } finally {
            direct.release();
        }

        // RFC-3339 fast-path parity with OffsetDateTime.parse across fractions, offsets, leap year & fallback
        String[] timestamps = {
            "2026-12-01T17:49:56Z",
            "2026-12-01T17:49:56.123Z",
            "2026-12-01T17:49:56.123456+02:00",
            "2024-02-29T23:59:59.987654321-05:30",
            "2000-02-29T00:00:00+00:00",
            "1969-12-31T23:59:59.500Z"
        };
        for (String ts : timestamps) {
            OffsetDateTime expected = OffsetDateTime.parse(ts);
            assertThat(net.dv8tion.jda.internal.utils.Helpers.parseOffsetDateTime(ts))
                    .isEqualTo(expected);
            assertThat(net.dv8tion.jda.internal.utils.Helpers.toTimestamp(ts))
                    .isEqualTo(expected.toInstant().toEpochMilli());
        }

        // MiscUtil.parseUnsignedLong fast path parity for 1..20 digit unsigned values & invalid inputs
        String[] validSnowflakes = {
            "0",
            "42",
            "123456789012345678",
            "1312345678901234567",
            "9223372036854775807",
            "9223372036854775808",
            "18446744073709551615"
        };
        for (String sf : validSnowflakes) {
            assertThat(net.dv8tion.jda.api.utils.MiscUtil.parseUnsignedLong(sf)).isEqualTo(Long.parseUnsignedLong(sf));
        }
        assertThatThrownBy(() -> net.dv8tion.jda.api.utils.MiscUtil.parseUnsignedLong(""))
                .isInstanceOf(NumberFormatException.class);
        assertThatThrownBy(() -> net.dv8tion.jda.api.utils.MiscUtil.parseUnsignedLong("-1"))
                .isInstanceOf(NumberFormatException.class);
        assertThatThrownBy(() -> net.dv8tion.jda.api.utils.MiscUtil.parseUnsignedLong("18446744073709551616"))
                .isInstanceOf(NumberFormatException.class);
    }

    @Test
    void testExTermNegativeLongsNilListCompressedAndFileUploadRefCount() throws Exception {
        // 1. Negative longs across int32 and int64 boundaries
        long[] values = {
            0L,
            1L,
            -1L,
            -256L,
            Integer.MIN_VALUE,
            (long) Integer.MIN_VALUE - 1L,
            -1_234_567_890_123_456L,
            Long.MIN_VALUE + 1L,
            Long.MIN_VALUE,
            Long.MAX_VALUE
        };
        Map<String, Object> numMap = new HashMap<>();
        for (int i = 0; i < values.length; i++) {
            numMap.put("v" + i, values[i]);
        }
        ByteBuf encodedBuf = ExTermEncoder.pack(numMap);
        Map<String, Object> decoded;
        try {
            decoded = ExTermDecoder.unpackMap(encodedBuf, false, false);
        } finally {
            encodedBuf.release();
        }
        for (int i = 0; i < values.length; i++) {
            assertThat(((Number) decoded.get("v" + i)).longValue()).isEqualTo(values[i]);
        }

        // 2. Empty DataArray (NIL tag 106) unpacks cleanly on both ByteBuf and ByteBuffer
        byte[] emptyListEtf = DataArray.empty().toETF();
        assertThat(ExTermDecoder.unpackList(Unpooled.wrappedBuffer(emptyListEtf)))
                .isEmpty();
        assertThat(ExTermDecoder.unpackList(ByteBuffer.wrap(emptyListEtf))).isEmpty();
        DataArray roundTrippedEmpty = DataArray.fromETF(emptyListEtf);
        assertThat(roundTrippedEmpty).isEmpty();
        roundTrippedEmpty.add("mutable");
        assertThat(roundTrippedEmpty.getString(0)).isEqualTo("mutable");

        // 3. COMPRESSED (tag 80) ETF maps and lists unpack on ByteBuf and ByteBuffer
        ByteBuf innerBuf = ExTermEncoder.pack(Map.of("ok", true, "neg", -9_000_000_000L));
        byte[] innerMap = new byte[innerBuf.readableBytes()];
        innerBuf.readBytes(innerMap);
        innerBuf.release();
        byte[] compressedMapEtf = wrapCompressedEtf(innerMap);
        Map<String, Object> unpackedCompressed = ExTermDecoder.unpackMap(Unpooled.wrappedBuffer(compressedMapEtf));
        assertThat(unpackedCompressed).containsEntry("ok", true).containsEntry("neg", -9_000_000_000L);
        assertThat(ExTermDecoder.unpackMap(ByteBuffer.wrap(compressedMapEtf), false, false))
                .containsEntry("neg", -9_000_000_000L);

        // 4. ExTermEncoder.pack throws on unsupported type without leaking pooled ByteBuf
        assertThatThrownBy(() -> ExTermEncoder.pack(new Object())).isInstanceOf(UnsupportedOperationException.class);

        // 4b. Nested COMPRESSED terms inside ETF LIST / MAP (eager, direct ByteBuf, and lazy skipTerm)
        byte[] nestedInnerMap = packToBytes(Map.of("k", "val", "n", 123));
        byte[] nestedCompressed = wrapCompressedEtf(nestedInnerMap);
        ByteArrayOutputStream nestedListStream = new ByteArrayOutputStream();
        nestedListStream.write(131);
        nestedListStream.write(108); // LIST
        nestedListStream.write(new byte[] {0, 0, 0, 2});
        nestedListStream.write(nestedCompressed, 1, nestedCompressed.length - 1);
        nestedListStream.write(new byte[] {97, 77}); // SMALL_INT 77
        nestedListStream.write(106); // NIL tail
        byte[] nestedListBytes = nestedListStream.toByteArray();

        assertThat(ExTermDecoder.unpackList(Unpooled.wrappedBuffer(nestedListBytes), false, false))
                .satisfies(list -> {
                    assertThat(list).hasSize(2);
                    assertThat((Map<?, ?>) list.get(0)).isEqualTo(Map.of("k", "val", "n", 123));
                    assertThat(list.get(1)).isEqualTo(77);
                });
        // Direct non-array ByteBuf + trailing item
        ByteBuf directNested = PooledByteBufAllocator.DEFAULT.directBuffer(nestedListBytes.length);
        try {
            directNested.writeBytes(nestedListBytes);
            List<Object> directUnpacked = ExTermDecoder.unpackList(directNested, false, false);
            assertThat(directUnpacked).hasSize(2);
            assertThat(directUnpacked.get(1)).isEqualTo(77);
            assertThat(directNested.isReadable()).isFalse();
        } finally {
            directNested.release();
        }

        // Lazy MAP skipping a nested COMPRESSED field must still reach later keys cleanly
        ByteArrayOutputStream lazyNestedMapStream = new ByteArrayOutputStream();
        lazyNestedMapStream.write(131);
        lazyNestedMapStream.write(116); // MAP
        lazyNestedMapStream.write(new byte[] {0, 0, 0, 2});
        byte[] k1 = packToBytes("comp");
        lazyNestedMapStream.write(k1, 1, k1.length - 1);
        lazyNestedMapStream.write(nestedCompressed, 1, nestedCompressed.length - 1);
        byte[] k2 = packToBytes("after");
        lazyNestedMapStream.write(k2, 1, k2.length - 1);
        lazyNestedMapStream.write(new byte[] {97, 99}); // SMALL_INT 99
        byte[] lazyNestedMap = lazyNestedMapStream.toByteArray();
        Map<String, Object> lazyRes = ExTermDecoder.unpackMap(ByteBuffer.wrap(lazyNestedMap), false, true);
        assertThat(lazyRes.get("after")).isEqualTo(99);
        assertThat((Map<?, ?>) lazyRes.get("comp")).isEqualTo(Map.of("k", "val", "n", 123));

        // 4c. Truncated 1-byte ETF payload & negative BINARY length must throw IllegalArgumentException
        assertThatThrownBy(() -> ExTermDecoder.unpack(Unpooled.wrappedBuffer(new byte[] {(byte) 131})))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ExTermDecoder.unpack(
                        ByteBuffer.wrap(new byte[] {(byte) 131, 116, 0, 0, 0, 1, 115, 1, 'a', 109, -1, -1, -1, -1})))
                .isInstanceOf(IllegalArgumentException.class);

        // 5. FileUpload.addPart with ByteBuf + distinct MediaType must release back to refCnt == 0
        ByteBuf buf =
                PooledByteBufAllocator.DEFAULT.directBuffer(16).writeBytes("hello".getBytes(StandardCharsets.UTF_8));
        try (FileUpload upload = FileUpload.fromData(buf, "test.png")) {
            MultipartBody.Builder mb = new MultipartBody.Builder();
            upload.addPart(mb, "files[0]", MediaType.PNG);
            MultipartBody body = mb.build();
            assertThat(buf.refCnt()).isGreaterThanOrEqualTo(2);
            assertThat(body.release()).isTrue();
        }
        assertThat(buf.refCnt()).isZero();
    }

    @Test
    void virtualThreadsAvoidPinningCodecScratchesAndLargePayloadsShrink() throws Exception {
        String largeValue = "x".repeat(80 * 1024);
        String largeJson = "{\"big\":\"" + largeValue + "\",\"n\":123}";
        byte[] largeBytes = largeJson.getBytes(StandardCharsets.UTF_8);

        // Large direct ByteBuf parse on platform thread succeeds and exercises scratch growth/shrink path
        ByteBuf directLarge = PooledByteBufAllocator.DEFAULT.directBuffer(largeBytes.length);
        try {
            directLarge.writeBytes(largeBytes);
            DataObject parsed = DataObject.fromJson(directLarge, false, false);
            assertThat(parsed.getString("big")).hasSize(80 * 1024);
            assertThat(parsed.getInt("n")).isEqualTo(123);
        } finally {
            directLarge.release();
        }

        // Virtual threads parse JSON/ETF and deduplicate ByteBuf strings cleanly
        byte[] rawEtf = packToBytes(Map.of("k", "val", "num", 77));
        byte[] compressedEtf = wrapCompressedEtf(rawEtf);
        AtomicReference<Throwable> vtError = new AtomicReference<>();
        Thread vt = Thread.ofVirtual().start(() -> {
            try {
                ByteBuf directJson = PooledByteBufAllocator.DEFAULT.directBuffer(largeBytes.length);
                ByteBuf directEtf = PooledByteBufAllocator.DEFAULT.directBuffer(compressedEtf.length);
                ByteBuf directStr = PooledByteBufAllocator.DEFAULT.directBuffer(16);
                try {
                    directJson.writeBytes(largeBytes);
                    DataObject obj = DataObject.fromJson(directJson, true, false);
                    assertThat(obj.getInt("n")).isEqualTo(123);
                    assertThat(obj.toString()).contains("\"n\":123");

                    directEtf.writeBytes(compressedEtf);
                    DataObject etfObj = DataObject.fromETF(directEtf, true, false);
                    assertThat(etfObj.getString("k")).isEqualTo("val");
                    assertThat(etfObj.getInt("num")).isEqualTo(77);

                    directStr.writeBytes("guild_id".getBytes(StandardCharsets.UTF_8));
                    String interned = StringDeduplicator.intern(
                            directStr, 0, directStr.readableBytes(), StandardCharsets.UTF_8, 64);
                    assertThat(interned).isEqualTo("guild_id");
                } finally {
                    directJson.release();
                    directEtf.release();
                    directStr.release();
                }
            } catch (Throwable t) {
                vtError.set(t);
            }
        });
        vt.join();
        assertThat(vtError.get()).isNull();
    }

    @Test
    void etfSnowflakeListsUseCompactLongListAndAvoidBoxedLongs() {
        List<Long> roleIds =
                List.of(100000000000000001L, 100000000000000002L, 100000000000000003L, Long.MAX_VALUE - 7L);
        byte[] etf = packToBytes(Map.of("roles", roleIds));

        // Both heap ByteBuf and direct ByteBuf ETF decoding must produce CompactLongList
        DataObject fromHeap = DataObject.fromETF(etf, false, false);
        assertThat(fromHeap.getArray("roles").toList()).isInstanceOf(CompactLongList.class);
        assertThat((List<Long>) fromHeap.getArray("roles").toLongList()).containsExactlyElementsOf(roleIds);
        assertThat(fromHeap.getArray("roles").getUnsignedLong(2)).isEqualTo(100000000000000003L);
        assertThat(fromHeap.getArray("roles").getLong(3, -1L)).isEqualTo(Long.MAX_VALUE - 7L);

        ByteBuf direct = PooledByteBufAllocator.DEFAULT.directBuffer(etf.length);
        try {
            direct.writeBytes(etf);
            DataObject fromDirect = DataObject.fromETF(direct, false, false);
            DataArray arr = fromDirect.getArray("roles");
            assertThat(arr.toList()).isInstanceOf(CompactLongList.class);
            assertThat(arr.getUnsignedLong(0)).isEqualTo(100000000000000001L);

            // Roundtrip via ExTermEncoder + mixed-type fallback mutation
            byte[] repacked = arr.toETF();
            assertThat((List<Long>) DataArray.fromETF(repacked, false, false).toLongList())
                    .containsExactlyElementsOf(roleIds);

            arr.add("mixed-role");
            assertThat(arr.getString(4)).isEqualTo("mixed-role");
            assertThat(arr.getUnsignedLong(1)).isEqualTo(100000000000000002L);
        } finally {
            direct.release();
        }

        // Small ETF maps (<= 6 keys) use Object2ObjectArrayMap; larger maps (> 6 keys) use Object2ObjectOpenHashMap
        Map<String, Object> smallMap = Map.of("tag", "TAG", "badge", "abc");
        Map<String, Object> largeMap =
                Map.of("k1", "v1", "k2", "v2", "k3", "v3", "k4", "v4", "k5", "v5", "k6", "v6", "k7", "v7");
        byte[] mapEtf = packToBytes(Map.of("small", smallMap, "large", largeMap, "items", List.of("a", "b")));
        DataObject decodedMaps = DataObject.fromETF(mapEtf, false, false);
        assertThat(decodedMaps.getObject("small").toMap()).isInstanceOf(Object2ObjectArrayMap.class);
        assertThat(decodedMaps.getObject("large").toMap()).isInstanceOf(Object2ObjectOpenHashMap.class);
        assertThat(decodedMaps.getArray("items").toList()).isInstanceOf(ObjectArrayList.class);
    }

    @Test
    void etfPrimitiveCollectionsCoverIntsDoublesAndByteStrings() {
        List<Integer> ints = List.of(0, 1, 255, 500, -42, Integer.MAX_VALUE);
        List<Double> doubles = List.of(1.5, -2.25, 0.0, 3.141592653589793);
        byte[] etf = packToBytes(Map.of("ints", ints, "doubles", doubles));

        // Heap ByteArrayCursor path
        DataObject fromHeap = DataObject.fromETF(etf, false, false);
        DataArray heapInts = fromHeap.getArray("ints");
        DataArray heapDoubles = fromHeap.getArray("doubles");
        assertThat(heapInts.toList()).isInstanceOf(CompactIntList.class);
        assertThat(heapDoubles.toList()).isInstanceOf(CompactDoubleList.class);
        assertThat(heapInts.getInt(3)).isEqualTo(500);
        assertThat(heapInts.getLong(4)).isEqualTo(-42L);
        assertThat(heapInts.getDouble(1)).isEqualTo(1.0);
        assertThat(heapDoubles.getDouble(3)).isEqualTo(3.141592653589793);
        assertThat(DataArray.fromETF(heapInts.toETF(), false, false).toList()).isEqualTo(ints);
        assertThat(DataArray.fromETF(heapDoubles.toETF(), false, false).toList())
                .isEqualTo(doubles);

        // Mixed-type promotion on CompactIntList and CompactDoubleList
        heapInts.add("tail");
        assertThat(heapInts.toList()).hasSize(7);
        assertThat(((CompactIntList) heapInts.toList()).hasPrimitives()).isFalse();
        assertThat(heapInts.getString(6)).isEqualTo("tail");
        heapDoubles.toList().set(0, "nan-str");
        assertThat(((CompactDoubleList) heapDoubles.toList()).hasPrimitives()).isFalse();
        assertThat(heapDoubles.getString(0)).isEqualTo("nan-str");

        // Direct ByteBuf ETF decoding path
        ByteBuf direct = PooledByteBufAllocator.DEFAULT.directBuffer(etf.length);
        try {
            direct.writeBytes(etf);
            DataObject fromDirect = DataObject.fromETF(direct, false, false);
            assertThat(fromDirect.getArray("ints").toList()).isInstanceOf(CompactIntList.class);
            assertThat(fromDirect.getArray("doubles").toList()).isInstanceOf(CompactDoubleList.class);
            assertThat(fromDirect.getArray("ints").getInt(5)).isEqualTo(Integer.MAX_VALUE);
        } finally {
            direct.release();
        }

        // ETF STRING tag (107) -> CompactByteList on both heap and direct ByteBuf
        byte[] etfString = new byte[] {(byte) 131, 107, 0, 4, 1, 2, 3, (byte) 200};
        Object byteHeapObj = ExTermDecoder.unpack(ByteBuffer.wrap(etfString), false, false);
        assertThat(byteHeapObj).isInstanceOf(CompactByteList.class);
        CompactByteList byteHeap = (CompactByteList) byteHeapObj;
        assertThat(byteHeap.getPrimitive(0)).isEqualTo((byte) 1);
        assertThat(byteHeap.get(3)).isEqualTo((byte) 200);
        ByteBuf directStr = PooledByteBufAllocator.DEFAULT.directBuffer(etfString.length);
        try {
            directStr.writeBytes(etfString);
            Object byteDirectObj = ExTermDecoder.unpack(directStr, false, false);
            assertThat(byteDirectObj).isInstanceOf(CompactByteList.class);
            assertThat(((CompactByteList) byteDirectObj).get(2)).isEqualTo((byte) 3);
        } finally {
            directStr.release();
        }

        // Lazy ETF list pass-through via DataArray + LazyList materialization
        List<Long> longPayload = new LongArrayList(64);
        for (int i = 0; i < 64; i++) {
            longPayload.add(100000000000000000L + i);
        }
        byte[] lazyEtf = packToBytes(Map.of("roles", longPayload));
        DataObject lazyObj = DataObject.fromETF(lazyEtf, false, true);
        DataArray lazyRoles = lazyObj.getArray("roles");
        assertThat(lazyRoles.toList()).isInstanceOf(LazyList.class);
        assertThat(lazyRoles.getUnsignedLong(63)).isEqualTo(100000000000000063L);
        assertThat(lazyRoles.toLongList().size()).isEqualTo(64);
        assertThat(lazyRoles.toLongSet().size()).isEqualTo(64);
        assertThat(((LazyList) lazyRoles.toList()).materialize()).isInstanceOf(CompactLongList.class);
    }

    @Test
    void jsonBuiltinPrimitiveNumericArraysAndSerialization() {
        JsonEngineType previous = resolveEngineType();
        try {
            SerializationUtil.setEngine(JsonEngineType.BUILTIN);
            String payload = "{\"ints\":[1,-5,42,1000000],"
                    + "\"longs\":[1000000000001,1000000000002,9000000000003],"
                    + "\"doubles\":[1.25,-0.5,3.5],"
                    + "\"mixedNum\":[1,1000000000000],"
                    + "\"mixedFloat\":[1,1.5],"
                    + "\"mixedStr\":[1,\"two\",3]}";

            for (DataObject obj : List.of(
                    DataObject.fromJson(payload),
                    DataObject.fromJson(Unpooled.wrappedBuffer(payload.getBytes(StandardCharsets.UTF_8)), false, false),
                    DataObject.fromJson(payload, false, true))) {
                List<Object> intsRaw = obj.getArray("ints").toList();
                assertThat(intsRaw instanceof LazyList ll ? ll.materialize() : intsRaw)
                        .isInstanceOf(CompactIntList.class);
                assertThat(obj.getArray("ints").getInt(2)).isEqualTo(42);
                List<Object> longsRaw = obj.getArray("longs").toList();
                assertThat(longsRaw instanceof LazyList ll ? ll.materialize() : longsRaw)
                        .isInstanceOf(CompactLongList.class);
                assertThat(obj.getArray("longs").getLong(1)).isEqualTo(1000000000002L);
                List<Object> doublesRaw = obj.getArray("doubles").toList();
                assertThat(doublesRaw instanceof LazyList ll ? ll.materialize() : doublesRaw)
                        .isInstanceOf(CompactDoubleList.class);
                assertThat(obj.getArray("doubles").getDouble(1)).isEqualTo(-0.5);

                // Heterogeneous numeric or typed arrays preserve exact element boxed types
                DataArray mixedNum = obj.getArray("mixedNum");
                assertThat(mixedNum.toList()).isNotInstanceOf(CompactIntList.class);
                assertThat(mixedNum.get(0)).isInstanceOf(Integer.class).isEqualTo(1);
                assertThat(mixedNum.get(1)).isInstanceOf(Long.class).isEqualTo(1000000000000L);

                DataArray mixedFloat = obj.getArray("mixedFloat");
                assertThat(mixedFloat.get(0)).isInstanceOf(Integer.class).isEqualTo(1);
                assertThat(mixedFloat.get(1)).isInstanceOf(Double.class).isEqualTo(1.5);

                assertThat(obj.getArray("mixedStr").toList()).containsExactly(1, "two", 3);

                DataObject roundtrip = DataObject.fromJson(Unpooled.wrappedBuffer(obj.toJson()));
                assertThat(roundtrip.getArray("ints").toList()).isInstanceOf(CompactIntList.class);
                assertThat(roundtrip.getArray("longs").toList()).isInstanceOf(CompactLongList.class);
                assertThat(roundtrip.getArray("doubles").toList()).isInstanceOf(CompactDoubleList.class);
            }

            // Fastutil primitive list direct JSON/ETF roundtrip through DataArray.fromCollection
            IntArrayList fastInts = new IntArrayList(new int[] {7, 8, 9});
            LongArrayList fastLongs = new LongArrayList(new long[] {1000000000010L, 1000000000020L});
            DoubleArrayList fastDoubles = new DoubleArrayList(new double[] {0.5, 2.5});
            ByteArrayList fastBytes = new ByteArrayList(new byte[] {10, 20});

            assertThat(DataArray.fromCollection(fastInts).toList()).isInstanceOf(CompactIntList.class);
            assertThat(DataArray.fromCollection(fastLongs).toList()).isInstanceOf(CompactLongList.class);
            assertThat(DataArray.fromCollection(fastDoubles).toList()).isInstanceOf(CompactDoubleList.class);
            assertThat(DataArray.fromCollection(fastBytes).toList()).isInstanceOf(CompactByteList.class);
            assertThat(DataArray.fromCollection(fastInts).toString()).isEqualTo("[7,8,9]");
            assertThat(DataArray.fromCollection(fastLongs).toString()).isEqualTo("[1000000000010,1000000000020]");
            assertThat(DataArray.fromCollection(fastDoubles).toString()).isEqualTo("[0.5,2.5]");
            assertThat(DataArray.fromCollection(fastBytes).toString()).isEqualTo("[10,20]");
            assertThat(DataArray.fromETF(DataArray.fromCollection(fastInts).toETF(), false, false)
                            .toList())
                    .containsExactly(7, 8, 9);
            assertThat(DataArray.fromETF(DataArray.fromCollection(fastDoubles).toETF(), false, false)
                            .toList())
                    .containsExactly(0.5, 2.5);
        } finally {
            SerializationUtil.setEngine(previous);
        }
    }

    @Test
    @SuppressWarnings("ReferenceEquality")
    void etfSwarAtomCacheCommonBinariesAndSmallMapDuplicates() throws Exception {
        // Build ETF map with lengths 0, 1, 7, 8, 9, 15, 16, 17, 48, 60 (both ATOM and BINARY keys),
        // placing an 8-byte atom value at the exact end of the byte[] to test packWord boundary safety.
        String[] keys = {
            "",
            "a",
            "k123456",
            "k1234567",
            "k12345678",
            "k12345678901234",
            "k123456789012345",
            "k1234567890123456",
            "k".repeat(48),
            "l".repeat(60)
        };
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        dos.writeByte(131);
        dos.writeByte(116); // MAP
        dos.writeInt(keys.length);
        for (int i = 0; i < keys.length; i++) {
            byte[] kb = keys[i].getBytes(StandardCharsets.UTF_8);
            if (i % 2 == 0) {
                dos.writeByte(119); // SMALL_ATOM_UTF8
                dos.writeByte(kb.length);
            } else {
                dos.writeByte(109); // BINARY
                dos.writeInt(kb.length);
            }
            dos.write(kb);
            // Put 8-byte binary at tail on last element
            byte[] vb = (i == keys.length - 1 ? "watching" : "val_" + i).getBytes(StandardCharsets.UTF_8);
            dos.writeByte(109);
            dos.writeInt(vb.length);
            dos.write(vb);
        }
        byte[] encoded = baos.toByteArray();
        Map<String, Object> first = ExTermDecoder.unpackMap(Unpooled.wrappedBuffer(encoded), false, false);
        Map<String, Object> second = ExTermDecoder.unpackMap(Unpooled.wrappedBuffer(encoded), false, false);
        for (String k : keys) {
            assertThat(second).containsKey(k);
        }
        assertThat(second.get("l".repeat(60))).isSameAs("watching");

        // Verify canonical identity for key <= 48 bytes from SWAR cache
        String k8First =
                first.keySet().stream().filter(k -> k.length() == 8).findFirst().orElseThrow();
        String k8Second = second.keySet().stream()
                .filter(k -> k.length() == 8)
                .findFirst()
                .orElseThrow();
        assertThat(k8Second == k8First).isTrue();
        String k16First = first.keySet().stream()
                .filter(k -> k.length() == 16)
                .findFirst()
                .orElseThrow();
        String k16Second = second.keySet().stream()
                .filter(k -> k.length() == 16)
                .findFirst()
                .orElseThrow();
        assertThat(k16Second == k16First).isTrue();
        String k48First = first.keySet().stream()
                .filter(k -> k.length() == 48)
                .findFirst()
                .orElseThrow();
        String k48Second = second.keySet().stream()
                .filter(k -> k.length() == 48)
                .findFirst()
                .orElseThrow();
        assertThat(k48Second == k48First).isTrue();

        // Common Discord binary literals return canonical interns without allocation
        String[] common = {
            "",
            "0",
            "dnd",
            "web",
            "idle",
            "0000",
            "online",
            "mobile",
            "custom",
            "offline",
            "desktop",
            "default",
            "playing",
            "watching",
            "invisible",
            "listening",
            "streaming",
            "competing"
        };
        DataObject commonObj = DataObject.empty();
        for (int i = 0; i < common.length; i++) {
            commonObj.put("f" + i, common[i]);
        }
        byte[] commonEtf = commonObj.toETF();
        Map<String, Object> decodedCommon =
                DataObject.fromETF(commonEtf, false, false).toMap();
        for (int i = 0; i < common.length; i++) {
            assertThat((String) decodedCommon.get("f" + i)).isSameAs(common[i]);
        }

        // Duplicate key in small ETF map (arity <= 6): last write wins cleanly
        ByteArrayOutputStream dupOut = new ByteArrayOutputStream();
        DataOutputStream dupDos = new DataOutputStream(dupOut);
        dupDos.writeByte(131);
        dupDos.writeByte(116);
        dupDos.writeInt(3);
        dupDos.writeByte(119);
        dupDos.writeByte(1);
        dupDos.writeBytes("a");
        dupDos.writeByte(97);
        dupDos.writeByte(1);
        dupDos.writeByte(119);
        dupDos.writeByte(1);
        dupDos.writeBytes("b");
        dupDos.writeByte(97);
        dupDos.writeByte(2);
        dupDos.writeByte(119);
        dupDos.writeByte(1);
        dupDos.writeBytes("a");
        dupDos.writeByte(97);
        dupDos.writeByte(9);
        Map<String, Object> dupMap =
                ExTermDecoder.unpackMap(Unpooled.wrappedBuffer(dupOut.toByteArray()), false, false);
        assertThat(dupMap).isInstanceOf(Object2ObjectArrayMap.class);
        assertThat(dupMap).containsEntry("a", 9).containsEntry("b", 2).hasSize(2);
    }

    @Test
    @SuppressWarnings("ReferenceEquality")
    void jsonVirtualThreadSharedKeysAndCompactSmallObjects() throws Exception {
        // Recursive nested objects spanning empty, small (1..6), and promoted (>6) sizes + duplicates
        String json = "{\"empty\":{},"
                + "\"small\":{\"a\":1,\"b\":\"two\",\"a\":9,\"nested\":{\"k7_1234\":true,\"k15_56789012345\":false}},"
                + "\"promoted\":{\"k0\":0,\"k1\":1,\"k2\":2,\"k3\":3,\"k4\":4,\"k5\":5,\"k6\":6,\"k1\":11,\"long_ascii_key_name_1234567890\":42}}";
        byte[] jsonBytes = json.getBytes(StandardCharsets.UTF_8);

        for (Map<String, Object> parsed : List.of(
                DataObject.fromJson(json, false, false).toMap(),
                DataObject.fromJson(Unpooled.wrappedBuffer(jsonBytes), false, false)
                        .toMap())) {
            assertThat(parsed.get("empty")).isInstanceOf(Object2ObjectArrayMap.class);
            assertThat(parsed.get("small")).isInstanceOf(Object2ObjectArrayMap.class);
            assertThat(parsed.get("promoted")).isInstanceOf(Object2ObjectOpenHashMap.class);

            @SuppressWarnings("unchecked")
            Map<String, Object> small = (Map<String, Object>) parsed.get("small");
            assertThat(small).containsEntry("a", 9).containsEntry("b", "two").hasSize(3);
            assertThat(small.get("nested")).isInstanceOf(Object2ObjectArrayMap.class);

            @SuppressWarnings("unchecked")
            Map<String, Object> promoted = (Map<String, Object>) parsed.get("promoted");
            assertThat(promoted)
                    .containsEntry("k1", 11)
                    .containsEntry("long_ascii_key_name_1234567890", 42)
                    .hasSize(8);
        }

        // Virtual threads hit SharedKeyTable on both ByteArrayParser and StringParser
        AtomicReference<Throwable> vtErr = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> {
            try {
                Map<String, Object> b1 = DataObject.fromJson(Unpooled.wrappedBuffer(jsonBytes), false, false)
                        .toMap();
                Map<String, Object> b2 = DataObject.fromJson(Unpooled.wrappedBuffer(jsonBytes), false, false)
                        .toMap();
                Map<String, Object> s1 = DataObject.fromJson(json, false, false).toMap();
                Map<String, Object> s2 = DataObject.fromJson(json, false, false).toMap();

                assertThat(b1.get("promoted")).isInstanceOf(Object2ObjectOpenHashMap.class);
                assertThat(s1.get("small")).isInstanceOf(Object2ObjectArrayMap.class);

                String bKey1 = b1.keySet().stream()
                        .filter("promoted"::equals)
                        .findFirst()
                        .orElseThrow();
                String bKey2 = b2.keySet().stream()
                        .filter("promoted"::equals)
                        .findFirst()
                        .orElseThrow();
                assertThat(bKey1 == bKey2).isTrue();

                String sKey1 = s1.keySet().stream()
                        .filter("promoted"::equals)
                        .findFirst()
                        .orElseThrow();
                String sKey2 = s2.keySet().stream()
                        .filter("promoted"::equals)
                        .findFirst()
                        .orElseThrow();
                assertThat(sKey1 == sKey2).isTrue();
            } catch (Throwable t) {
                vtErr.set(t);
            } finally {
                latch.countDown();
            }
        });
        latch.await();
        assertThat(vtErr.get()).isNull();
    }
}
