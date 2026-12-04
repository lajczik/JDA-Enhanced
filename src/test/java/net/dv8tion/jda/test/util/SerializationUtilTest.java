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
import net.dv8tion.jda.api.GatewayEncoding;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.exceptions.ParsingException;
import net.dv8tion.jda.api.sharding.DefaultShardManagerBuilder;
import net.dv8tion.jda.api.utils.Compression;
import net.dv8tion.jda.api.utils.JsonEngineType;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.api.utils.data.SerializableData;
import net.dv8tion.jda.internal.utils.SerializationUtil;
import net.dv8tion.jda.internal.utils.config.MetaConfig;
import net.dv8tion.jda.internal.utils.config.flags.ConfigFlag;
import net.dv8tion.jda.internal.utils.config.sharding.ShardingMetaConfig;
import net.dv8tion.jda.internal.utils.json.BuiltinJsonEngine;
import net.dv8tion.jda.internal.utils.json.Fastjson2Engine;
import net.dv8tion.jda.internal.utils.json.Jackson2Engine;
import net.dv8tion.jda.internal.utils.json.Jackson3Engine;
import net.dv8tion.jda.internal.utils.requestbody.JsonRequestBody;
import net.dv8tion.jda.test.AbstractSnapshotTest;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SerializationUtilTest extends AbstractSnapshotTest {
    private static JsonEngineType resolveCurrentEngineType() {
        return switch (SerializationUtil.getEngineName()) {
            case "Fastjson 2.x" -> JsonEngineType.FASTJSON2;
            case "Jackson 3.x" -> JsonEngineType.JACKSON3;
            case "Jackson 2.x" -> JsonEngineType.JACKSON2;
            default -> JsonEngineType.BUILTIN;
        };
    }

    @Test
    void testEngineActive() {
        assertThat(SerializationUtil.getEngineName()).isEqualTo("builtin");
        assertThat(SerializationUtil.getEngine()).isNotNull();
    }

    @Test
    void testResolveEngineExplicitOptions() {
        assertThat(SerializationUtil.resolveEngine("builtin").getName()).isEqualTo("builtin");
        assertThat(SerializationUtil.resolveEngine("jda").getName()).isEqualTo("builtin");
        assertThat(SerializationUtil.resolveEngine("fastjson2").getName()).isEqualTo("Fastjson 2.x");
        assertThat(SerializationUtil.resolveEngine("fastjson2.x").getName()).isEqualTo("Fastjson 2.x");
        assertThat(SerializationUtil.resolveEngine("jackson2").getName()).isEqualTo("Jackson 2.x");
        assertThat(SerializationUtil.resolveEngine("jackson3").getName()).isEqualTo("Jackson 3.x");
        assertThat(SerializationUtil.resolveEngine(null).getName()).isEqualTo("builtin");
    }

    @Test
    void testJsonEngineTypeEnumAndSwitching() {
        assertThat(JsonEngineType.BUILTIN.isSupported()).isTrue();
        assertThat(JsonEngineType.FASTJSON2.isSupported()).isTrue();
        assertThat(JsonEngineType.JACKSON3.isSupported()).isTrue();
        assertThat(JsonEngineType.JACKSON2.isSupported()).isTrue();

        assertThat(JsonEngineType.fromKey("builtin")).isEqualTo(JsonEngineType.BUILTIN);
        assertThat(JsonEngineType.fromKey("jda")).isEqualTo(JsonEngineType.BUILTIN);
        assertThat(JsonEngineType.fromKey("fastjson")).isNull();
        assertThat(JsonEngineType.fromKey("fastjson2")).isEqualTo(JsonEngineType.FASTJSON2);
        assertThat(JsonEngineType.fromKey("fastjson2.x")).isEqualTo(JsonEngineType.FASTJSON2);
        assertThat(JsonEngineType.fromKey("jackson3")).isEqualTo(JsonEngineType.JACKSON3);
        assertThat(JsonEngineType.fromKey("jackson2")).isEqualTo(JsonEngineType.JACKSON2);

        assertThat(JsonEngineType.BUILTIN.getDependencyExample()).isEqualTo("bundled");
        assertThat(JsonEngineType.FASTJSON2.getDependencyExample()).isEqualTo("com.alibaba.fastjson2:fastjson2");
        assertThat(JsonEngineType.JACKSON3.getDependencyExample()).isEqualTo("tools.jackson.core:jackson-databind");
        assertThat(JsonEngineType.JACKSON2.getDependencyExample())
                .isEqualTo("com.fasterxml.jackson.core:jackson-databind");
        assertThat(JsonEngineType.FASTJSON2.getDependency()).isEqualTo("com.alibaba.fastjson2:fastjson2");
        assertThat(JsonEngineType.JACKSON3.getDependency()).isEqualTo("tools.jackson.core:jackson-databind");
        assertThat(JsonEngineType.JACKSON3.getSuggestedDependency()).isEqualTo("tools.jackson.core:jackson-databind");

        // Test manual engine switching with guaranteed restore
        JsonEngineType previous = resolveCurrentEngineType();
        try {
            SerializationUtil.setEngine(JsonEngineType.FASTJSON2);
            assertThat(SerializationUtil.getEngineName()).isEqualTo("Fastjson 2.x");

            SerializationUtil.setEngine(JsonEngineType.JACKSON3);
            assertThat(SerializationUtil.getEngineName()).isEqualTo("Jackson 3.x");

            SerializationUtil.setEngine(JsonEngineType.JACKSON2);
            assertThat(SerializationUtil.getEngineName()).isEqualTo("Jackson 2.x");

            SerializationUtil.setEngine(JsonEngineType.BUILTIN);
            assertThat(SerializationUtil.getEngineName()).isEqualTo("builtin");
        } finally {
            SerializationUtil.setEngine(previous);
        }
    }

    @Test
    void testJDABuilderAndShardManagerBuilderSetJsonEngine() {
        JDABuilder jdaBuilder = JDABuilder.createDefault("test-token");
        jdaBuilder.setJsonEngine(JsonEngineType.BUILTIN);

        DefaultShardManagerBuilder shardBuilder = DefaultShardManagerBuilder.createDefault("test-token");
        shardBuilder.setJsonEngine(JsonEngineType.JACKSON3);
    }

    @Test
    void testMetaConfigJsonEngine() {
        MetaConfig metaConfig = new MetaConfig(2048, null, null, ConfigFlag.getDefault(), JsonEngineType.JACKSON2);
        assertThat(metaConfig.getJsonEngine()).isEqualTo(JsonEngineType.JACKSON2);

        ShardingMetaConfig shardingMetaConfig = new ShardingMetaConfig(
                2048,
                null,
                null,
                ConfigFlag.getDefault(),
                Compression.NONE,
                GatewayEncoding.JSON,
                JsonEngineType.JACKSON3);
        assertThat(shardingMetaConfig.getJsonEngine()).isEqualTo(JsonEngineType.JACKSON3);
    }

    @Test
    void testToJson() {
        DataObject request = DataObject.empty().put("name", "test").put("mentionable", true);

        byte[] json = SerializationUtil.toJson(request);
        assertThat(json).isNotEmpty();

        assertWithSnapshot(DataObject.fromJson(Unpooled.wrappedBuffer(json)));
    }

    @Test
    void testJsonRequestBody() throws Exception {
        DataObject original = DataObject.empty().put("name", "Test role");
        JsonRequestBody body = new JsonRequestBody(original);

        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        body.writeTo(outputStream);

        Map<String, Object> output = SerializationUtil.fromJson(
                SerializationUtil.getMapType(), Unpooled.wrappedBuffer(outputStream.toByteArray()));
        assertThat(output.get("name")).isEqualTo("Test role");
    }

    @Test
    void testFromJsonByteBuf() {
        String json = "{\"name\":\"jda-bot\",\"active\":true,\"count\":42}";
        ByteBuf buf = Unpooled.wrappedBuffer(json.getBytes(StandardCharsets.UTF_8));

        Map<String, Object> map = SerializationUtil.fromJson(SerializationUtil.getMapType(), buf);
        assertThat(map).containsEntry("name", "jda-bot");
        assertThat(map).containsEntry("active", true);
        assertThat(map).containsEntry("count", 42);
    }

    @Test
    void testFromJsonInputStreamAndReader() {
        String json = "[\"first\", \"second\", \"third\"]";

        List<Object> fromStream = SerializationUtil.fromJson(
                SerializationUtil.getListType(), new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
        assertThat(fromStream).containsExactly("first", "second", "third");

        List<Object> fromReader = SerializationUtil.fromJson(SerializationUtil.getListType(), new StringReader(json));
        assertThat(fromReader).containsExactly("first", "second", "third");
    }

    @Test
    void testFromJsonString() {
        String json = "{\"key\":\"value\"}";
        Map<String, Object> map = SerializationUtil.fromJson(SerializationUtil.getMapType(), json);
        assertThat(map).containsEntry("key", "value");
    }

    @Test
    void testToJsonStringPrettyAndCompact() {
        Map<String, Object> data = new HashMap<>();
        data.put("b", 2);
        data.put("a", 1);

        String compact = SerializationUtil.toJsonString(data, false);
        assertThat(compact).doesNotContain("\n");

        String pretty = SerializationUtil.toJsonString(data, true);
        assertThat(pretty).contains("\n");
        // Keys should be ordered alphabetically
        assertThat(pretty.indexOf("\"a\"")).isLessThan(pretty.indexOf("\"b\""));
    }

    @Test
    void testToShallowJsonString() {
        Map<String, Object> root = new HashMap<>();
        root.put("primitive", "value");

        Map<String, Object> nestedObj = new HashMap<>();
        nestedObj.put("innerKey", "innerValue");
        root.put("nested", nestedObj);

        List<String> nestedList = List.of("item1", "item2");
        root.put("list", nestedList);

        String shallow = SerializationUtil.toShallowJsonString(root);
        assertThat(shallow).contains("\"primitive\":\"value\"");
        assertThat(shallow).contains("truncated object");
        assertThat(shallow).contains("truncated array");
    }

    @Test
    void testInvalidJsonThrowsParsingException() {
        String invalidJson = "{invalid json}";
        assertThatThrownBy(() -> SerializationUtil.fromJson(SerializationUtil.getMapType(), invalidJson))
                .isInstanceOf(ParsingException.class);

        ByteBuf invalidBuf = Unpooled.wrappedBuffer(invalidJson.getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> SerializationUtil.fromJson(SerializationUtil.getMapType(), invalidBuf))
                .isInstanceOf(ParsingException.class);
    }

    // --- Direct Tests for BuiltinJsonEngine ---

    @Test
    void testBuiltinJsonEngineSerializationAndDeserialization() {
        BuiltinJsonEngine engine = new BuiltinJsonEngine();
        assertThat(engine.getName()).isEqualTo("builtin");

        Map<String, Object> map = new HashMap<>();
        map.put("b", 2);
        map.put("a", 1);
        map.put("nested", Map.of("z", "quote\"\\\n\t", "empty", List.of()));

        // Compact
        String compact = engine.toJsonString(map, false);
        assertThat(compact).doesNotContain("\n");

        // Pretty
        String pretty = engine.toJsonString(map, true);
        assertThat(pretty).contains("\n  ");
        assertThat(pretty.indexOf("\"a\"")).isLessThan(pretty.indexOf("\"b\""));

        // Bytes & OutputStream
        byte[] bytes = engine.toJson(map);
        assertThat(bytes).isNotEmpty();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        engine.writeJson(baos, map);
        assertThat(engine.fromJsonMap(baos.toByteArray())).containsEntry("a", 1).containsEntry("b", 2);

        // From String
        Map<String, Object> parsedMap = engine.fromJsonMap(compact);
        assertThat(parsedMap).containsEntry("a", 1).containsEntry("b", 2);
        assertThat(engine.fromJsonMap(pretty)).containsEntry("a", 1).containsEntry("b", 2);

        // From ByteBuf
        ByteBuf buf = Unpooled.wrappedBuffer(bytes);
        Map<String, Object> bufMap = engine.fromJsonMap(buf);
        assertThat(bufMap).containsEntry("a", 1).containsEntry("b", 2);

        // From InputStream & Reader
        Map<String, Object> streamMap = engine.fromJsonMap(new ByteArrayInputStream(bytes));
        assertThat(streamMap).containsEntry("a", 1);
        Map<String, Object> readerMap = engine.fromJsonMap(new StringReader(compact));
        assertThat(readerMap).containsEntry("a", 1);

        // List parsing
        String jsonList = "[\"one\", \"two\"]";
        List<Object> list = engine.fromJsonList(jsonList);
        assertThat(list).containsExactly("one", "two");

        // ByteBuf writing
        ByteBuf target = Unpooled.buffer();
        try {
            engine.writeJson(target, map);
            assertThat(target.readableBytes()).isGreaterThan(0);
        } finally {
            target.release();
        }

        // Shallow string
        Map<String, Object> root = new HashMap<>();
        root.put("primitive", "val");
        root.put("nested", Map.of("key", "val"));
        root.put("list", List.of("x", "y"));

        String shallow = engine.toShallowJsonString(root);
        assertThat(shallow).contains("\"primitive\":\"val\"");
        assertThat(shallow).contains("truncated object");
        assertThat(shallow).contains("truncated array");

        // Error handling
        assertThatThrownBy(() -> engine.fromJsonMap("{invalid json}")).isInstanceOf(ParsingException.class);
    }

    // --- Direct Tests for Jackson2Engine ---

    @Test
    void testJackson2EngineSerializationAndDeserialization() {
        Jackson2Engine engine = new Jackson2Engine();
        assertThat(engine.getName()).isEqualTo("Jackson 2.x");

        Map<String, Object> map = new HashMap<>();
        map.put("b", 2);
        map.put("a", 1);

        String compact = engine.toJsonString(map, false);
        assertThat(compact).doesNotContain("\n");

        String pretty = engine.toJsonString(map, true);
        assertThat(pretty).contains("\n");
        assertThat(pretty.indexOf("\"a\"")).isLessThan(pretty.indexOf("\"b\""));

        byte[] bytes = engine.toJson(map);
        assertThat(bytes).isNotEmpty();

        Map<String, Object> parsedMap = engine.fromJsonMap(compact);
        assertThat(parsedMap).containsEntry("a", 1).containsEntry("b", 2);

        Map<String, Object> streamMap = engine.fromJsonMap(new ByteArrayInputStream(bytes));
        assertThat(streamMap).containsEntry("a", 1);

        List<Object> list = engine.fromJsonList("[\"alpha\", \"beta\"]");
        assertThat(list).containsExactly("alpha", "beta");

        Map<String, Object> root = new HashMap<>();
        root.put("primitive", "val");
        root.put("nested", Map.of("key", "val"));
        root.put("list", List.of("x", "y"));

        String shallow = engine.toShallowJsonString(root);
        assertThat(shallow).contains("\"nested\":\"{…truncated object…}\"");
        assertThat(shallow).contains("\"list\":\"[…truncated array…]\"");

        assertThatThrownBy(() -> engine.fromJsonMap("{invalid}")).isInstanceOf(ParsingException.class);
    }

    // --- Direct Tests for Jackson3Engine ---

    @Test
    void testJackson3EngineSerializationAndDeserialization() {
        Jackson3Engine engine = new Jackson3Engine();
        assertThat(engine.getName()).isEqualTo("Jackson 3.x");

        Map<String, Object> map = new HashMap<>();
        map.put("b", 2);
        map.put("a", 1);

        String compact = engine.toJsonString(map, false);
        assertThat(compact).doesNotContain("\n");

        String pretty = engine.toJsonString(map, true);
        assertThat(pretty).contains("\n");
        assertThat(pretty.indexOf("\"a\"")).isLessThan(pretty.indexOf("\"b\""));

        byte[] bytes = engine.toJson(map);
        assertThat(bytes).isNotEmpty();

        Map<String, Object> parsedMap = engine.fromJsonMap(compact);
        assertThat(parsedMap).containsEntry("a", 1).containsEntry("b", 2);

        List<Object> list = engine.fromJsonList("[\"x\", \"y\"]");
        assertThat(list).containsExactly("x", "y");

        assertThatThrownBy(() -> engine.fromJsonMap("{invalid}")).isInstanceOf(ParsingException.class);
    }

    // --- Direct Tests for Fastjson2Engine ---

    @Test
    void testFastjson2EngineSerializationAndDeserialization() {
        Fastjson2Engine engine = new Fastjson2Engine();
        assertThat(engine.getName()).isEqualTo("Fastjson 2.x");

        Map<String, Object> map = new HashMap<>();
        map.put("b", 2);
        map.put("a", 1);
        map.put("nested", DataObject.empty().put("k", "v"));

        String compact = engine.toJsonString(map, false);
        assertThat(compact).doesNotContain("\n");

        String pretty = engine.toJsonString(map, true);
        assertThat(pretty).contains("\n");
        assertThat(pretty.indexOf("\"a\"")).isLessThan(pretty.indexOf("\"b\""));

        byte[] bytes = engine.toJson(map);
        assertThat(bytes).isNotEmpty();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        engine.writeJson(out, map);
        assertThat(out.toByteArray()).isEqualTo(bytes);

        ByteBuf byteBuf = PooledByteBufAllocator.DEFAULT.directBuffer();
        try {
            engine.writeJson(byteBuf, map);
            Map<String, Object> parsedDirect = engine.fromJsonMap(byteBuf, true, false);
            assertThat(parsedDirect).containsEntry("a", 1).containsEntry("b", 2);
            assertThat(parsedDirect.get("nested")).isInstanceOf(Map.class);
        } finally {
            byteBuf.release();
        }

        Map<String, Object> parsedMap = engine.fromJsonMap(compact);
        assertThat(parsedMap).containsEntry("a", 1).containsEntry("b", 2);

        List<Object> list = engine.fromJsonList("[\"x\", \"y\"]");
        assertThat(list).containsExactly("x", "y");

        Map<String, Object> root = new HashMap<>();
        root.put("primitive", "val");
        root.put("nested", Map.of("key", "val"));
        root.put("list", List.of("x", "y"));

        String shallow = engine.toShallowJsonString(root);
        assertThat(shallow).contains("\"nested\":\"{…truncated object…}\"");
        assertThat(shallow).contains("\"list\":\"[…truncated array…]\"");

        byte[] pojoBytes = "{\"name\":\"bot\",\"count\":42}".getBytes(StandardCharsets.UTF_8);
        TestPojo pojo = engine.fromJson(TestPojo.class, pojoBytes);
        assertThat(pojo.name).isEqualTo("bot");
        assertThat(pojo.count).isEqualTo(42);

        assertThatThrownBy(() -> engine.fromJsonMap("{invalid}")).isInstanceOf(ParsingException.class);
        assertThatThrownBy(() -> engine.fromJsonMap("{\"a\":1} trailing")).isInstanceOf(ParsingException.class);
        assertThatThrownBy(() -> engine.fromJsonList("[1,2] trailing")).isInstanceOf(ParsingException.class);
    }

    @Test
    void testBuiltinJsonEngineRejectsPojos() {
        BuiltinJsonEngine engine = new BuiltinJsonEngine();
        assertThatThrownBy(() -> engine.toJson(new Object())).isInstanceOf(ParsingException.class);
        assertThatThrownBy(() -> engine.toJsonString(new Object(), false)).isInstanceOf(ParsingException.class);
        assertThatThrownBy(() -> engine.fromJson(Object.class, "{}".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    // --- BuiltinJsonEngine Java 21 SWAR, Number & Writer Edge-Case Tests ---

    @Test
    void testFastJsonSwarStringBoundariesAndEscapes() {
        BuiltinJsonEngine engine = new BuiltinJsonEngine();
        int[] lengths = {0, 1, 7, 8, 9, 15, 16, 17, 32, 64};
        Map<String, Object> payload = new HashMap<>();
        for (int len : lengths) {
            String key = "k".repeat(Math.max(1, len));
            String val = "a".repeat(len);
            payload.put(key, val);
        }
        payload.put("utf8", "Zażółć gęślą jaźń 🚀🔥");
        for (int escOffset = 0; escOffset <= 9; escOffset++) {
            String withQuote = "x".repeat(escOffset) + "\"quote\"\\" + "\n\t";
            payload.put("esc_" + escOffset, withQuote);
        }

        byte[] jsonBytes = engine.toJson(payload);
        String jsonStr = engine.toJsonString(payload, false);

        assertThat(engine.fromJsonMap(jsonBytes)).isEqualTo(payload);
        assertThat(engine.fromJsonMap(jsonStr)).isEqualTo(payload);

        // Dedup path for SWAR keys & values (ASCII + UTF-8)
        ByteBuf direct = PooledByteBufAllocator.DEFAULT.directBuffer(jsonBytes.length);
        try {
            direct.writeBytes(jsonBytes);
            Map<String, Object> fromDirect = engine.fromJsonMap(direct, true, false);
            assertThat(fromDirect).isEqualTo(payload);
            assertThat(direct.readableBytes()).isZero();
        } finally {
            direct.release();
        }

        // Unescaped control character must fail on both byte[] and direct ByteBuf
        String badJson = "{\"a\":\"bad\u0007char\"}";
        byte[] badBytes = badJson.getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> engine.fromJsonMap(badBytes)).isInstanceOf(ParsingException.class);
        ByteBuf badDirect = PooledByteBufAllocator.DEFAULT.directBuffer(badBytes.length);
        try {
            badDirect.writeBytes(badBytes);
            assertThatThrownBy(() -> engine.fromJsonMap(badDirect)).isInstanceOf(ParsingException.class);
        } finally {
            badDirect.release();
        }
    }

    @Test
    void testFastJsonNumberBoundariesAndValidation() {
        BuiltinJsonEngine engine = new BuiltinJsonEngine();
        String json = "{"
                + "\"zero\":0,"
                + "\"negZeroInt\":-0,"
                + "\"negZeroDouble\":-0.0,"
                + "\"intMin\":" + Integer.MIN_VALUE + ","
                + "\"intMax\":" + Integer.MAX_VALUE + ","
                + "\"longMin\":" + Long.MIN_VALUE + ","
                + "\"longMax\":" + Long.MAX_VALUE + ","
                + "\"bigInt\":123456789012345678901,"
                + "\"clinger1\":4.2,"
                + "\"clinger2\":123.456,"
                + "\"clinger3\":0.0000001,"
                + "\"clinger4\":1e15,"
                + "\"clinger5\":1e-10,"
                + "\"fallback1\":1e30,"
                + "\"fallback2\":1.7976931348623157e308,"
                + "\"fallback3\":12345678901234567.5"
                + "}";

        for (Map<String, Object> parsed :
                List.of(engine.fromJsonMap(json), engine.fromJsonMap(json.getBytes(StandardCharsets.UTF_8)))) {
            assertThat(parsed.get("zero")).isEqualTo(0);
            assertThat(parsed.get("negZeroInt")).isEqualTo(0);
            assertThat(Double.doubleToRawLongBits((Double) parsed.get("negZeroDouble")))
                    .isEqualTo(Double.doubleToRawLongBits(-0.0));
            assertThat(parsed.get("intMin")).isEqualTo(Integer.MIN_VALUE);
            assertThat(parsed.get("intMax")).isEqualTo(Integer.MAX_VALUE);
            assertThat(parsed.get("longMin")).isEqualTo(Long.MIN_VALUE);
            assertThat(parsed.get("longMax")).isEqualTo(Long.MAX_VALUE);
            assertThat(parsed.get("bigInt")).isEqualTo(new BigInteger("123456789012345678901"));
            assertThat(parsed.get("clinger1")).isEqualTo(4.2);
            assertThat(parsed.get("clinger2")).isEqualTo(123.456);
            assertThat(parsed.get("clinger3")).isEqualTo(0.0000001);
            assertThat(parsed.get("clinger4")).isEqualTo(1e15);
            assertThat(parsed.get("clinger5")).isEqualTo(1e-10);
            assertThat(parsed.get("fallback1")).isEqualTo(1e30);
            assertThat(parsed.get("fallback2")).isEqualTo(1.7976931348623157e308);
            assertThat(parsed.get("fallback3")).isEqualTo(Double.parseDouble("12345678901234567.5"));
        }

        for (String invalid : List.of("{\"n\":01}", "{\"n\":1.}", "{\"n\":1e}", "{\"n\":-}")) {
            assertThatThrownBy(() -> engine.fromJsonMap(invalid)).isInstanceOf(ParsingException.class);
            assertThatThrownBy(() -> engine.fromJsonMap(invalid.getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(ParsingException.class);
        }
    }

    @Test
    void testFastJsonDirectAndHeapByteBufLazyEagerAndReentrantWriter() {
        BuiltinJsonEngine engine = new BuiltinJsonEngine();
        Map<String, Object> nested = new HashMap<>();
        for (int i = 0; i < 20; i++) {
            nested.put("field_" + i, "value_" + i);
        }
        Map<String, Object> payload = Map.of("id", 42, "nested", nested);
        byte[] encoded = engine.toJson(payload);

        // Pooled direct ByteBuf eager + lazy
        ByteBuf direct = PooledByteBufAllocator.DEFAULT.directBuffer(encoded.length);
        ByteBuf heap = PooledByteBufAllocator.DEFAULT.heapBuffer(encoded.length);
        try {
            direct.writeBytes(encoded);
            assertThat(engine.fromJsonMap(direct, true, false)).isEqualTo(payload);

            direct.readerIndex(0);
            Map<String, Object> lazyDirect = engine.fromJsonMap(direct, true, true);
            assertThat(lazyDirect.get("id")).isEqualTo(42);
            assertThat(lazyDirect.get("nested")).isEqualTo(nested);

            heap.writeBytes(encoded);
            assertThat(engine.fromJsonMap(heap, true, false)).isEqualTo(payload);
        } finally {
            direct.release();
            heap.release();
        }

        // Re-entrant SerializableData invoking DataObject.toString() during writeJson(ByteBuf, ...)
        SerializableData reentrant = () -> {
            String inner = DataObject.empty().put("nestedCall", true).toString();
            return DataObject.empty().put("inner", inner).put("outer", 123);
        };
        ByteBuf target = PooledByteBufAllocator.DEFAULT.directBuffer(128);
        try {
            engine.writeJson(target, reentrant);
            Map<String, Object> decoded = engine.fromJsonMap(target);
            assertThat(decoded.get("outer")).isEqualTo(123);
            assertThat((String) decoded.get("inner")).contains("\"nestedCall\":true");
        } finally {
            target.release();
        }
    }

    @Test
    void testFastJsonEiselLemireMatchesDoubleParseDouble() {
        BuiltinJsonEngine engine = new BuiltinJsonEngine();
        Random rng = new Random(20261202L);
        StringBuilder sb = new StringBuilder(200_000);
        String[] samples = new String[5_000];
        sb.append('[');
        int idx = 0;

        // Edge boundary values (16..18 digits, extreme exponents, subnormals, ties, -0.0)
        String[] fixed = {
            "0.0",
            "-0.0",
            "0.0e-500",
            "-0.0e500",
            "0.12345678901234567",
            "52.230675600000004",
            "1.25e-18",
            "1e-308",
            "2.2250738585072014e-308",
            "4.9e-324",
            "1.7976931348623157e308",
            "9007199254740992.5",
            "9007199254740993.5",
            "-999999999999999999.0e-18",
            "123456789012345678e-300",
            "123456789012345678e290"
        };
        for (String s : fixed) {
            if (idx > 0) {
                sb.append(',');
            }
            samples[idx++] = s;
            sb.append(s);
        }

        while (idx < samples.length) {
            long mantissa = Math.abs(rng.nextLong()) % 999_999_999_999_999_999L + 1L;
            int exp = -325 + rng.nextInt(630);
            String str = (rng.nextBoolean() ? "-" : "") + mantissa + "e" + exp;
            samples[idx++] = str;
            sb.append(',').append(str);
        }
        sb.append(']');

        String jsonStr = sb.toString();
        byte[] jsonBytes = jsonStr.getBytes(StandardCharsets.UTF_8);

        List<Object> fromStr = engine.fromJsonList(jsonStr);
        List<Object> fromBytes = engine.fromJsonList(jsonBytes);
        for (int i = 0; i < samples.length; i++) {
            long expectedBits = Double.doubleToRawLongBits(Double.parseDouble(samples[i]));
            assertThat(Double.doubleToRawLongBits(((Number) fromStr.get(i)).doubleValue()))
                    .as("String parity for %s", samples[i])
                    .isEqualTo(expectedBits);
            assertThat(Double.doubleToRawLongBits(((Number) fromBytes.get(i)).doubleValue()))
                    .as("Bytes parity for %s", samples[i])
                    .isEqualTo(expectedBits);
        }
    }

    public static final class TestPojo {
        public String name;
        public int count;
    }
}
