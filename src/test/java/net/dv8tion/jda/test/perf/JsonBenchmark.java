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

package net.dv8tion.jda.test.perf;

import com.sun.management.ThreadMXBean;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import net.dv8tion.jda.api.utils.JsonEngineType;
import net.dv8tion.jda.internal.utils.json.BuiltinJsonEngine;
import net.dv8tion.jda.internal.utils.json.Fastjson2Engine;
import net.dv8tion.jda.internal.utils.json.Jackson2Engine;
import net.dv8tion.jda.internal.utils.json.Jackson3Engine;
import net.dv8tion.jda.internal.utils.json.JsonEngine;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Multi-scenario JSON latency and allocation benchmark comparing {@code builtin},
 * {@code Fastjson 2.x}, {@code Jackson 3.x}, and {@code Jackson 2.x} across realistic Discord bot workloads.
 *
 * <p>Run via {@code ./gradlew jsonBenchmark}.
 */
public final class JsonBenchmark {
    private static volatile Object blackhole;
    private static volatile long blackholeLong;

    private JsonBenchmark() {}

    public static void main(String[] args) throws Exception {
        if (args.length >= 2 && "--cold".equals(args[0])) {
            runColdChild(args[1]);
            return;
        }

        System.out.println("=== JDA-Enhanced Multi-Scenario JSON Benchmark ===");
        System.out.printf("Java %s (%s)%n%n", System.getProperty("java.version"), System.getProperty("java.vm.name"));

        runColdComparison();

        byte[] tinyBytes = "{\"t\":null,\"s\":null,\"op\":11,\"d\":null}".getBytes(StandardCharsets.UTF_8);
        String msgStr = buildMessagePayload();
        byte[] msgBytes = msgStr.getBytes(StandardCharsets.UTF_8);
        byte[] guild50kBytes = buildGuildPayload(40, 80, 120).getBytes(StandardCharsets.UTF_8);
        byte[] ready600kBytes = buildGuildPayload(120, 220, 1800).getBytes(StandardCharsets.UTF_8);
        byte[] floatHeavyBytes = buildFloatHeavyPayload(400).getBytes(StandardCharsets.UTF_8);
        byte[] utf8EscapeBytes = buildUtf8EscapedPayload(250).getBytes(StandardCharsets.UTF_8);
        byte[] highCardLongKeysBytes = buildLongKeyDeepPayload(300, 18).getBytes(StandardCharsets.UTF_8);

        System.out.printf(
                "%nPayload sizes: tiny=%d B | msg=%d B | guild50k=%.1f KB | ready600k=%.1f KB | floats=%.1f KB | utf8Esc=%.1f KB | longKeysDeep=%.1f KB%n",
                tinyBytes.length,
                msgBytes.length,
                guild50kBytes.length / 1024.0,
                ready600kBytes.length / 1024.0,
                floatHeavyBytes.length / 1024.0,
                utf8EscapeBytes.length / 1024.0,
                highCardLongKeysBytes.length / 1024.0);

        JsonEngine[] engines = {
            new BuiltinJsonEngine(), new Fastjson2Engine(), new Jackson3Engine(), new Jackson2Engine()
        };

        Map<String, Object> msgMap = engines[0].fromJsonMap(msgBytes);
        Map<String, Object> guild50kMap = engines[0].fromJsonMap(guild50kBytes);
        Map<String, Object> floatMap = engines[0].fromJsonMap(floatHeavyBytes);

        // Parse benchmarks
        printHeader("1. Small & Gateway Hot Path (Latency us/op | Alloc B/op)");
        for (JsonEngine e : engines) {
            runSmallScenarios(e, tinyBytes, msgStr, msgBytes);
        }

        printHeader("2. Large Startup Payloads: 50 KB Guild & 600 KB Ready (>256 KB scratch)");
        for (JsonEngine e : engines) {
            runLargeStartupScenarios(e, guild50kBytes, ready600kBytes);
        }

        printHeader("3. Stress Edge Workloads: Floats, Escapes/UTF-8, High-Card Long Keys & Deep Nesting");
        for (JsonEngine e : engines) {
            runStressScenarios(e, floatHeavyBytes, utf8EscapeBytes, highCardLongKeysBytes);
        }

        printHeader("4. Serialization: ByteBuf, byte[], compact/pretty String & float-heavy");
        for (JsonEngine e : engines) {
            runSerializationScenarios(e, msgMap, guild50kMap, floatMap);
        }

        // Suppress unused static field warnings cleanly via one read
        if (blackholeLong == Long.MIN_VALUE && blackhole == JsonBenchmark.class) {
            System.out.println();
        }
    }

    private static void printHeader(String title) {
        System.out.println();
        System.out.println("--- " + title + " ---");
    }

    private static void runColdComparison() throws Exception {
        printHeader("0. Cold JVM Startup (Subprocess: 1st READY parse + first 400 gateway frames)");
        String javaBin = ProcessHandle.current().info().command().orElse(System.getProperty("java.home") + "/bin/java");
        String cp = System.getProperty("java.class.path");

        for (String key : List.of(
                JsonEngineType.BUILTIN.getKey(),
                JsonEngineType.FASTJSON2.getKey(),
                JsonEngineType.JACKSON3.getKey(),
                JsonEngineType.JACKSON2.getKey())) {
            int runs = 3;
            double bestInitMs = Double.POSITIVE_INFINITY;
            double bestFirstReadyMs = Double.POSITIVE_INFINITY;
            double bestStartupBurstMs = Double.POSITIVE_INFINITY;

            for (int r = 0; r < runs; r++) {
                ProcessBuilder pb = new ProcessBuilder(
                        javaBin,
                        "--enable-native-access=ALL-UNNAMED",
                        "-cp",
                        cp,
                        JsonBenchmark.class.getName(),
                        "--cold",
                        key);
                pb.redirectErrorStream(true);
                Process p = pb.start();
                try (BufferedReader br =
                        new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.startsWith("COLD_RESULT ")) {
                            String[] parts = line.split(" ");
                            bestInitMs = Math.min(bestInitMs, Double.parseDouble(parts[2]));
                            bestFirstReadyMs = Math.min(bestFirstReadyMs, Double.parseDouble(parts[3]));
                            bestStartupBurstMs = Math.min(bestStartupBurstMs, Double.parseDouble(parts[4]));
                        }
                    }
                }
                p.waitFor();
            }
            System.out.printf(
                    Locale.ROOT,
                    "%-12s | engineInit=%6.2f ms | 1stReady(600KB)=%6.2f ms | 400-frameStartupBurst=%7.2f ms%n",
                    key,
                    bestInitMs,
                    bestFirstReadyMs,
                    bestStartupBurstMs);
        }
    }

    private static void runColdChild(String key) {
        byte[] readyBytes = buildGuildPayload(120, 220, 1800).getBytes(StandardCharsets.UTF_8);
        byte[] guildBytes = buildGuildPayload(40, 80, 120).getBytes(StandardCharsets.UTF_8);
        byte[] msgBytes = buildMessagePayload().getBytes(StandardCharsets.UTF_8);

        ByteBuf readyBuf = PooledByteBufAllocator.DEFAULT.directBuffer(readyBytes.length);
        ByteBuf guildBuf = PooledByteBufAllocator.DEFAULT.directBuffer(guildBytes.length);
        ByteBuf msgBuf = PooledByteBufAllocator.DEFAULT.directBuffer(msgBytes.length);
        try {
            readyBuf.writeBytes(readyBytes);
            guildBuf.writeBytes(guildBytes);
            msgBuf.writeBytes(msgBytes);

            long t0 = System.nanoTime();
            JsonEngine engine = JsonEngineType.fromKey(key).createEngine();
            long t1 = System.nanoTime();

            readyBuf.readerIndex(0);
            Map<String, Object> ready = engine.fromJsonMap(readyBuf, true, false);
            long t2 = System.nanoTime();

            long sink = ready.size();
            for (int i = 0; i < 20; i++) {
                guildBuf.readerIndex(0);
                sink += engine.fromJsonMap(guildBuf, true, false).size();
            }
            for (int i = 0; i < 380; i++) {
                msgBuf.readerIndex(0);
                sink += engine.fromJsonMap(msgBuf, true, false).size();
            }
            long t3 = System.nanoTime();
            blackholeLong = sink;

            System.out.printf(
                    Locale.ROOT,
                    "COLD_RESULT %s %.3f %.3f %.3f%n",
                    key,
                    (t1 - t0) / 1e6,
                    (t2 - t1) / 1e6,
                    (t3 - t2) / 1e6);
        } finally {
            readyBuf.release();
            guildBuf.release();
            msgBuf.release();
        }
    }

    private static void runSmallScenarios(JsonEngine e, byte[] tinyBytes, String msgStr, byte[] msgBytes) {
        ByteBuf tinyBuf =
                PooledByteBufAllocator.DEFAULT.directBuffer(tinyBytes.length).writeBytes(tinyBytes);
        ByteBuf msgDirect =
                PooledByteBufAllocator.DEFAULT.directBuffer(msgBytes.length).writeBytes(msgBytes);
        ByteBuf msgHeap =
                PooledByteBufAllocator.DEFAULT.heapBuffer(msgBytes.length).writeBytes(msgBytes);
        try {
            Result tiny = measure(5000, 40_000, () -> {
                tinyBuf.readerIndex(0);
                blackhole = e.fromJsonMap(tinyBuf, false, false);
            });
            Result rStr = measure(5000, 25_000, () -> blackhole = e.fromJsonMap(msgStr, false, false));
            Result rHeap = measure(5000, 25_000, () -> {
                msgHeap.readerIndex(0);
                blackhole = e.fromJsonMap(msgHeap, false, false);
            });
            Result rDirectNoDedup = measure(5000, 25_000, () -> {
                msgDirect.readerIndex(0);
                blackhole = e.fromJsonMap(msgDirect, false, false);
            });
            Result rDirectDedup = measure(5000, 25_000, () -> {
                msgDirect.readerIndex(0);
                blackhole = e.fromJsonMap(msgDirect, true, false);
            });

            System.out.printf(
                    Locale.ROOT,
                    "%-12s | tiny=%5.2fus(%4.0fB) | msgStr=%5.2fus(%4.0fB) | msgHeap=%5.2fus(%4.0fB) | msgDir=%5.2fus(%4.0fB) | msgDir+Dedup=%5.2fus(%4.0fB)%n",
                    e.getName(),
                    tiny.us,
                    tiny.bytes,
                    rStr.us,
                    rStr.bytes,
                    rHeap.us,
                    rHeap.bytes,
                    rDirectNoDedup.us,
                    rDirectNoDedup.bytes,
                    rDirectDedup.us,
                    rDirectDedup.bytes);
        } finally {
            tinyBuf.release();
            msgDirect.release();
            msgHeap.release();
        }
    }

    private static void runLargeStartupScenarios(JsonEngine e, byte[] guild50kBytes, byte[] ready600kBytes) {
        ByteBuf g50k = PooledByteBufAllocator.DEFAULT
                .directBuffer(guild50kBytes.length)
                .writeBytes(guild50kBytes);
        ByteBuf r600k = PooledByteBufAllocator.DEFAULT
                .directBuffer(ready600kBytes.length)
                .writeBytes(ready600kBytes);
        try {
            Result gEagerNoDedup = measure(600, 2500, () -> {
                g50k.readerIndex(0);
                blackhole = e.fromJsonMap(g50k, false, false);
            });
            Result gEagerDedup = measure(600, 2500, () -> {
                g50k.readerIndex(0);
                blackhole = e.fromJsonMap(g50k, true, false);
            });
            Result gLazySel = measure(600, 4000, () -> {
                g50k.readerIndex(0);
                Map<String, Object> root = e.fromJsonMap(g50k, true, true);
                @SuppressWarnings("unchecked")
                Map<String, Object> d = (Map<String, Object>) root.get("d");
                blackhole = d.get("id");
                blackhole = d.get("name");
                blackhole = d.get("member_count");
            });
            Result r600Eager = measure(80, 200, () -> {
                r600k.readerIndex(0);
                blackhole = e.fromJsonMap(r600k, true, false);
            });
            Result r600LazySel = measure(150, 400, () -> {
                r600k.readerIndex(0);
                Map<String, Object> root = e.fromJsonMap(r600k, true, true);
                @SuppressWarnings("unchecked")
                Map<String, Object> d = (Map<String, Object>) root.get("d");
                blackhole = d.get("id");
                blackhole = d.get("name");
            });

            System.out.printf(
                    Locale.ROOT,
                    "%-12s | 50K_eager=%6.1fus(%4.0fKB) | 50K_dedup=%6.1fus(%4.0fKB) | 50K_lazySel=%5.1fus(%3.0fKB) | 600K_eager=%7.1fus(%5.0fKB) | 600K_lazySel=%6.1fus(%4.0fKB)%n",
                    e.getName(),
                    gEagerNoDedup.us,
                    gEagerNoDedup.bytes / 1024.0,
                    gEagerDedup.us,
                    gEagerDedup.bytes / 1024.0,
                    gLazySel.us,
                    gLazySel.bytes / 1024.0,
                    r600Eager.us,
                    r600Eager.bytes / 1024.0,
                    r600LazySel.us,
                    r600LazySel.bytes / 1024.0);
        } finally {
            g50k.release();
            r600k.release();
        }
    }

    private static void runStressScenarios(
            JsonEngine e, byte[] floatHeavyBytes, byte[] utf8EscapeBytes, byte[] longKeyDeepBytes) {
        ByteBuf floatBuf = PooledByteBufAllocator.DEFAULT
                .directBuffer(floatHeavyBytes.length)
                .writeBytes(floatHeavyBytes);
        ByteBuf utfBuf = PooledByteBufAllocator.DEFAULT
                .directBuffer(utf8EscapeBytes.length)
                .writeBytes(utf8EscapeBytes);
        ByteBuf keyBuf = PooledByteBufAllocator.DEFAULT
                .directBuffer(longKeyDeepBytes.length)
                .writeBytes(longKeyDeepBytes);
        try {
            Result floats = measure(800, 3000, () -> {
                floatBuf.readerIndex(0);
                blackhole = e.fromJsonMap(floatBuf, false, false);
            });
            Result utfEsc = measure(800, 3000, () -> {
                utfBuf.readerIndex(0);
                blackhole = e.fromJsonMap(utfBuf, false, false);
            });
            Result longKeys = measure(800, 3000, () -> {
                keyBuf.readerIndex(0);
                blackhole = e.fromJsonMap(keyBuf, false, false);
            });

            System.out.printf(
                    Locale.ROOT,
                    "%-12s | floatHeavy=%6.1fus(%4.0fKB) | utf8Escaped=%6.1fus(%4.0fKB) | longKeysDeep=%6.1fus(%4.0fKB)%n",
                    e.getName(),
                    floats.us,
                    floats.bytes / 1024.0,
                    utfEsc.us,
                    utfEsc.bytes / 1024.0,
                    longKeys.us,
                    longKeys.bytes / 1024.0);
        } finally {
            floatBuf.release();
            utfBuf.release();
            keyBuf.release();
        }
    }

    private static void runSerializationScenarios(
            JsonEngine e, Map<String, Object> msgMap, Map<String, Object> guildMap, Map<String, Object> floatMap) {
        ByteBuf out = PooledByteBufAllocator.DEFAULT.directBuffer(128 * 1024);
        try {
            Result writeMsg = measure(5000, 25_000, () -> {
                out.clear();
                e.writeJson(out, msgMap);
                blackholeLong = out.readableBytes();
            });
            Result writeGuild = measure(600, 2500, () -> {
                out.clear();
                e.writeJson(out, guildMap);
                blackholeLong = out.readableBytes();
            });
            Result writeFloats = measure(600, 2500, () -> {
                out.clear();
                e.writeJson(out, floatMap);
                blackholeLong = out.readableBytes();
            });
            Result toJsonBytes = measure(5000, 25_000, () -> blackhole = e.toJson(msgMap));
            Result toJsonCompact = measure(5000, 25_000, () -> blackhole = e.toJsonString(msgMap, false));
            Result toJsonPretty = measure(3000, 10_000, () -> blackhole = e.toJsonString(msgMap, true));

            System.out.printf(
                    Locale.ROOT,
                    "%-12s | wMsgBuf=%5.2fus(%4.0fB) | wGuildBuf=%6.1fus(%4.0fB) | wFloatBuf=%6.1fus(%4.0fB) | toBytes=%5.2fus | toStr=%5.2fus | pretty=%5.2fus%n",
                    e.getName(),
                    writeMsg.us,
                    writeMsg.bytes,
                    writeGuild.us,
                    writeGuild.bytes,
                    writeFloats.us,
                    writeFloats.bytes,
                    toJsonBytes.us,
                    toJsonCompact.us,
                    toJsonPretty.us);
        } finally {
            out.release();
        }
    }

    private record Result(double us, double bytes) {}

    private static Result measure(int warmup, int iters, Runnable task) {
        ThreadMXBean mx = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!mx.isThreadAllocatedMemoryEnabled()) {
            mx.setThreadAllocatedMemoryEnabled(true);
        }
        long tid = Thread.currentThread().threadId();

        for (int i = 0; i < warmup; i++) {
            task.run();
        }

        double bestUs = Double.POSITIVE_INFINITY;
        double bestBytes = Double.POSITIVE_INFINITY;
        for (int round = 0; round < 3; round++) {
            long b0 = mx.getThreadAllocatedBytes(tid);
            long t0 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                task.run();
            }
            long dt = System.nanoTime() - t0;
            long b1 = mx.getThreadAllocatedBytes(tid);
            bestUs = Math.min(bestUs, dt / 1000.0 / iters);
            bestBytes = Math.min(bestBytes, (double) (b1 - b0) / iters);
        }
        return new Result(bestUs, bestBytes);
    }

    private static String buildMessagePayload() {
        return "{\"t\":\"MESSAGE_CREATE\",\"s\":1042,\"op\":0,\"d\":{"
                + "\"id\":\"1234567890123456789\",\"channel_id\":\"987654321098765432\",\"guild_id\":\"111222333444555666\","
                + "\"content\":\"Hello world! Checking performance of gateway JSON parsing and dispatch in JDA-Enhanced.\","
                + "\"timestamp\":\"2026-11-28T18:00:00.000000+00:00\",\"tts\":false,\"mention_everyone\":false,"
                + "\"mentions\":[],\"mention_roles\":[],\"attachments\":[],\"embeds\":[],\"flags\":0,"
                + "\"author\":{\"id\":\"222333444555666777\",\"username\":\"lajczi\",\"discriminator\":\"0\",\"avatar\":\"a_1234567890abcdef\",\"bot\":false},"
                + "\"member\":{\"roles\":[\"333444555666777888\",\"444555666777888999\"],\"joined_at\":\"2024-01-01T00:00:00.000000+00:00\",\"deaf\":false,\"mute\":false}"
                + "}}";
    }

    private static String buildGuildPayload(int roleCount, int channelCount, int memberCount) {
        StringBuilder sb = new StringBuilder(Math.max(4096, memberCount * 420));
        sb.append("{\"t\":\"GUILD_CREATE\",\"s\":42,\"op\":0,\"d\":{\"id\":\"123456789012345678\","
                        + "\"name\":\"Bench Guild\",\"icon\":\"a_123456\",\"owner_id\":\"987654321098765432\","
                        + "\"member_count\":")
                .append(memberCount)
                .append(",\"large\":true,\"roles\":[");
        for (int i = 0; i < roleCount; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"id\":\"")
                    .append(100000000000000000L + i)
                    .append("\",\"name\":\"Role ")
                    .append(i)
                    .append("\",\"color\":")
                    .append(i * 100)
                    .append(",\"hoist\":false,\"position\":")
                    .append(i)
                    .append(",\"permissions\":\"1071698529857\",\"managed\":false,\"mentionable\":true}");
        }
        sb.append("],\"channels\":[");
        for (int i = 0; i < channelCount; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"id\":\"")
                    .append(200000000000000000L + i)
                    .append("\",\"type\":0,\"name\":\"channel-")
                    .append(i)
                    .append("\",\"position\":")
                    .append(i)
                    .append(",\"topic\":\"Channel topic text for benchmark number ")
                    .append(i)
                    .append("\",\"nsfw\":false,\"rate_limit_per_user\":0}");
        }
        sb.append("],\"members\":[");
        for (int i = 0; i < memberCount; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"user\":{\"id\":\"")
                    .append(300000000000000000L + i)
                    .append("\",\"username\":\"user_")
                    .append(i)
                    .append("\",\"discriminator\":\"0\",\"global_name\":\"User ")
                    .append(i)
                    .append(
                            "\",\"avatar\":\"abcdef123456\",\"bot\":false},\"roles\":[\"100000000000000001\",\"100000000000000002\"],\"joined_at\":\"2025-01-01T00:00:00.000000+00:00\",\"deaf\":false,\"mute\":false}");
        }
        sb.append("]}}");
        return sb.toString();
    }

    private static String buildFloatHeavyPayload(int items) {
        StringBuilder sb = new StringBuilder(items * 110);
        sb.append("{\"items\":[");
        for (int i = 0; i < items; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"lat\":")
                    .append(52.2296756 + i * 0.001)
                    .append(",\"lon\":")
                    .append(-21.0122287 + i * 0.001)
                    .append(",\"precise\":0.12345678901234567,\"sci\":1.25e-18,\"int\":")
                    .append(i * 1000)
                    .append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String buildUtf8EscapedPayload(int items) {
        StringBuilder sb = new StringBuilder(items * 120);
        sb.append("{\"messages\":[");
        for (int i = 0; i < items; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"author\":\"Użytkownik_")
                    .append(i)
                    .append("_🚀\",\"content\":\"Linia \\\"testowa\\\" nr ")
                    .append(i)
                    .append("\\nZażółć gęślą jaźń \\t 🔥 日本語 \\u002B\"}");
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String buildLongKeyDeepPayload(int keys, int depth) {
        StringBuilder sb = new StringBuilder(keys * 80 + depth * 60);
        sb.append('{');
        for (int i = 0; i < keys; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("\"very_long_property_key_exceeding_16_and_48_bytes_")
                    .append(i)
                    .append("\":")
                    .append(i);
        }
        sb.append(",\"deep\":");
        for (int d = 0; d < depth; d++) {
            sb.append("{\"level_property_name_").append(d).append("\":");
        }
        sb.append("\"leaf\"");
        for (int d = 0; d < depth; d++) {
            sb.append('}');
        }
        sb.append('}');
        return sb.toString();
    }
}
