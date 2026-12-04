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

import com.sun.management.HotSpotDiagnosticMXBean;
import com.sun.management.VMOption;
import io.netty.buffer.ByteBuf;
import org.slf4j.Logger;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.management.ManagementFactory;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Lock-free fixed-size cache backed by {@link String#intern()} on cache misses.
 *
 * <p>Avoids native JVM string-table contention on repeated keys and values (such as snowflakes,
 * event names, and Discord enum strings) while preserving canonical identity guarantees.
 */
public final class StringDeduplicator {
    private static final int CACHE_BUCKETS = 2048;
    private static final int CACHE_MASK = CACHE_BUCKETS - 1;
    private static final int MAX_STRING_LEN = 64;
    private static final VarHandle LONG_LE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final String JVM_FLAG_MSG =
            "JVM flag -XX:+UseStringDeduplication is already enabled; JDA string deduplication will be disabled.";
    private static final boolean DETECTED_JVM_STRING_DEDUP = detectJvmStringDeduplication();
    private static volatile Boolean jvmStringDeduplicationOverride = null;
    private static volatile boolean warnedOnExplicitUse = false;

    private static final ByteEntry[] BYTE_CACHE = new ByteEntry[CACHE_BUCKETS << 1];
    private static final String[] STRING_CACHE = new String[CACHE_BUCKETS << 1];
    private static final ThreadLocal<byte[]> BYTEBUF_SCRATCH = ThreadLocal.withInitial(() -> new byte[128]);

    private StringDeduplicator() {}

    private static boolean detectJvmStringDeduplication() {
        try {
            HotSpotDiagnosticMXBean bean = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
            if (bean != null) {
                VMOption option = bean.getVMOption("UseStringDeduplication");
                if (option != null) {
                    return "true".equalsIgnoreCase(option.getValue());
                }
            }
        } catch (Throwable ignored) {
            // Fall through to input-argument inspection on non-HotSpot JVMs
        }
        boolean enabled = false;
        try {
            for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
                if ("-XX:+UseStringDeduplication".equals(arg)) {
                    enabled = true;
                } else if ("-XX:-UseStringDeduplication".equals(arg)) {
                    enabled = false;
                }
            }
        } catch (Throwable ignored) {
            // Ignore restricted RuntimeMXBean environments
        }
        return enabled;
    }

    public static boolean isJvmStringDeduplicationEnabled() {
        Boolean override = jvmStringDeduplicationOverride;
        return override != null ? override : DETECTED_JVM_STRING_DEDUP;
    }

    public static void setJvmStringDeduplicationOverrideForTests(@Nullable Boolean enabled) {
        jvmStringDeduplicationOverride = enabled;
        warnedOnExplicitUse = false;
    }

    public static boolean resolveBuilderOption(boolean enable, @Nonnull Logger logger) {
        if (enable && isJvmStringDeduplicationEnabled()) {
            logger.warn(JVM_FLAG_MSG);
            return false;
        }
        return enable;
    }

    public static boolean resolveExplicitOption(boolean enable, @Nonnull Logger logger) {
        if (enable && isJvmStringDeduplicationEnabled()) {
            warnOnce(logger);
            return false;
        }
        return enable;
    }

    public static void warnOnce(@Nonnull Logger logger) {
        if (!warnedOnExplicitUse) {
            warnedOnExplicitUse = true;
            logger.warn(JVM_FLAG_MSG);
        }
    }

    public static String internAscii(byte[] bytes, int off, int len) {
        return internFast(bytes, off, len, true, StandardCharsets.ISO_8859_1);
    }

    public static String internUtf8(byte[] bytes, int off, int len) {
        return internFast(bytes, off, len, false, StandardCharsets.UTF_8);
    }

    private static String internFast(byte[] bytes, int off, int len, boolean iso88591, Charset charset) {
        if (len == 0) {
            return "";
        }
        if (len > MAX_STRING_LEN) {
            return new String(bytes, off, len, charset);
        }
        int hash = hashBytes(bytes, off, len);
        int idx = ((hash ^ (hash >>> 16)) & CACHE_MASK) << 1;
        ByteEntry slot0 = BYTE_CACHE[idx];
        if (matchesByteEntry(slot0, hash, iso88591, bytes, off, len)) {
            return slot0.value;
        }
        ByteEntry slot1 = BYTE_CACHE[idx + 1];
        if (matchesByteEntry(slot1, hash, iso88591, bytes, off, len)) {
            BYTE_CACHE[idx + 1] = slot0;
            BYTE_CACHE[idx] = slot1;
            return slot1.value;
        }
        String interned = new String(bytes, off, len, charset).intern();
        BYTE_CACHE[idx + 1] = slot0;
        BYTE_CACHE[idx] = new ByteEntry(Arrays.copyOfRange(bytes, off, off + len), interned, hash, iso88591);
        return interned;
    }

    private static boolean matchesByteEntry(
            ByteEntry entry, int hash, boolean iso88591, byte[] bytes, int off, int len) {
        return entry != null
                && entry.hash == hash
                && entry.iso88591 == iso88591
                && entry.bytes.length == len
                && Arrays.equals(bytes, off, off + len, entry.bytes, 0, len);
    }

    public static String intern(byte[] bytes, int off, int len, Charset charset) {
        return intern(bytes, off, len, charset, MAX_STRING_LEN);
    }

    public static String intern(byte[] bytes, int off, int len, Charset charset, int maxLen) {
        if (len == 0) {
            return "";
        }
        if (len > maxLen) {
            return new String(bytes, off, len, charset);
        }
        boolean iso88591;
        if (StandardCharsets.UTF_8.equals(charset) || StandardCharsets.US_ASCII.equals(charset)) {
            iso88591 = false;
        } else if (StandardCharsets.ISO_8859_1.equals(charset)) {
            iso88591 = true;
        } else {
            return new String(bytes, off, len, charset);
        }
        return internFast(bytes, off, len, iso88591, charset);
    }

    public static String intern(ByteBuf buffer, int readerIndex, int len, Charset charset, int maxLen) {
        if (len == 0) {
            return "";
        }
        if (buffer.hasArray()) {
            return intern(buffer.array(), buffer.arrayOffset() + readerIndex, len, charset, maxLen);
        }
        if (len > maxLen) {
            return buffer.toString(readerIndex, len, charset);
        }
        if (!Thread.currentThread().isVirtual()) {
            byte[] scratch = BYTEBUF_SCRATCH.get();
            if (len <= scratch.length) {
                buffer.getBytes(readerIndex, scratch, 0, len);
                return intern(scratch, 0, len, charset, maxLen);
            }
        }
        boolean iso88591;
        if (StandardCharsets.UTF_8.equals(charset) || StandardCharsets.US_ASCII.equals(charset)) {
            iso88591 = false;
        } else if (StandardCharsets.ISO_8859_1.equals(charset)) {
            iso88591 = true;
        } else {
            return buffer.toString(readerIndex, len, charset);
        }
        int hash = hashByteBuf(buffer, readerIndex, len);
        int idx = ((hash ^ (hash >>> 16)) & CACHE_MASK) << 1;
        ByteEntry slot0 = BYTE_CACHE[idx];
        if (slot0 != null
                && slot0.hash == hash
                && slot0.iso88591 == iso88591
                && slot0.bytes.length == len
                && equalsByteBuf(buffer, readerIndex, slot0.bytes)) {
            return slot0.value;
        }
        ByteEntry slot1 = BYTE_CACHE[idx + 1];
        if (slot1 != null
                && slot1.hash == hash
                && slot1.iso88591 == iso88591
                && slot1.bytes.length == len
                && equalsByteBuf(buffer, readerIndex, slot1.bytes)) {
            BYTE_CACHE[idx + 1] = slot0;
            BYTE_CACHE[idx] = slot1;
            return slot1.value;
        }
        String interned = buffer.toString(readerIndex, len, charset).intern();
        byte[] keyBytes = new byte[len];
        buffer.getBytes(readerIndex, keyBytes);
        BYTE_CACHE[idx + 1] = slot0;
        BYTE_CACHE[idx] = new ByteEntry(keyBytes, interned, hash, iso88591);
        return interned;
    }

    public static String intern(String s) {
        if (s == null || s.isEmpty() || s.length() > MAX_STRING_LEN) {
            return s;
        }
        int hash = s.hashCode();
        int idx = ((hash ^ (hash >>> 16)) & CACHE_MASK) << 1;
        String slot0 = STRING_CACHE[idx];
        if (slot0 != null && slot0.equals(s)) {
            return slot0;
        }
        String slot1 = STRING_CACHE[idx + 1];
        if (slot1 != null && slot1.equals(s)) {
            STRING_CACHE[idx + 1] = slot0;
            STRING_CACHE[idx] = slot1;
            return slot1;
        }
        String interned = s.intern();
        STRING_CACHE[idx + 1] = slot0;
        STRING_CACHE[idx] = interned;
        return interned;
    }

    public static String intern(String src, int off, int len) {
        if (len == 0) {
            return "";
        }
        if (len > MAX_STRING_LEN) {
            return src.substring(off, off + len);
        }
        int hash = 0;
        for (int i = 0; i < len; i++) {
            hash = 31 * hash + src.charAt(off + i);
        }
        int idx = ((hash ^ (hash >>> 16)) & CACHE_MASK) << 1;
        String slot0 = STRING_CACHE[idx];
        if (slot0 != null && slot0.length() == len && src.regionMatches(off, slot0, 0, len)) {
            return slot0;
        }
        String slot1 = STRING_CACHE[idx + 1];
        if (slot1 != null && slot1.length() == len && src.regionMatches(off, slot1, 0, len)) {
            STRING_CACHE[idx + 1] = slot0;
            STRING_CACHE[idx] = slot1;
            return slot1;
        }
        String interned = src.substring(off, off + len).intern();
        STRING_CACHE[idx + 1] = slot0;
        STRING_CACHE[idx] = interned;
        return interned;
    }

    public static String intern(StringBuilder sb) {
        int len = sb.length();
        if (len == 0) {
            return "";
        }
        if (len > MAX_STRING_LEN) {
            return sb.toString();
        }
        int hash = 0;
        for (int i = 0; i < len; i++) {
            hash = 31 * hash + sb.charAt(i);
        }
        int idx = ((hash ^ (hash >>> 16)) & CACHE_MASK) << 1;
        String slot0 = STRING_CACHE[idx];
        if (slot0 != null && slot0.length() == len && equalsChars(sb, slot0, len)) {
            return slot0;
        }
        String slot1 = STRING_CACHE[idx + 1];
        if (slot1 != null && slot1.length() == len && equalsChars(sb, slot1, len)) {
            STRING_CACHE[idx + 1] = slot0;
            STRING_CACHE[idx] = slot1;
            return slot1;
        }
        String interned = sb.toString().intern();
        STRING_CACHE[idx + 1] = slot0;
        STRING_CACHE[idx] = interned;
        return interned;
    }

    public static String intern(char[] chars, int len) {
        if (len == 0) {
            return "";
        }
        if (len > MAX_STRING_LEN) {
            return new String(chars, 0, len);
        }
        int hash = 0;
        for (int i = 0; i < len; i++) {
            hash = 31 * hash + chars[i];
        }
        int idx = ((hash ^ (hash >>> 16)) & CACHE_MASK) << 1;
        String slot0 = STRING_CACHE[idx];
        if (slot0 != null && slot0.length() == len && equalsChars(chars, slot0, len)) {
            return slot0;
        }
        String slot1 = STRING_CACHE[idx + 1];
        if (slot1 != null && slot1.length() == len && equalsChars(chars, slot1, len)) {
            STRING_CACHE[idx + 1] = slot0;
            STRING_CACHE[idx] = slot1;
            return slot1;
        }
        String interned = new String(chars, 0, len).intern();
        STRING_CACHE[idx + 1] = slot0;
        STRING_CACHE[idx] = interned;
        return interned;
    }

    @SuppressWarnings("unchecked")
    public static void deduplicateMap(Map<String, Object> map) {
        if (map == null || map instanceof LazyMap || map.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            switch (entry.getValue()) {
                case String s -> {
                    if (s.length() <= MAX_STRING_LEN) {
                        entry.setValue(intern(s));
                    }
                }
                case LazyMap lm -> {}
                case LazyList ll -> {}
                case Map<?, ?> m -> deduplicateMap((Map<String, Object>) m);
                case List<?> l -> deduplicateList((List<Object>) l);
                case null, default -> {}
            }
        }
    }

    @SuppressWarnings("unchecked")
    public static void deduplicateList(List<Object> list) {
        if (list == null || list instanceof LazyList || list.isEmpty()) {
            return;
        }
        for (int i = 0, n = list.size(); i < n; i++) {
            switch (list.get(i)) {
                case String s -> {
                    if (s.length() <= MAX_STRING_LEN) {
                        list.set(i, intern(s));
                    }
                }
                case LazyMap lm -> {}
                case LazyList ll -> {}
                case Map<?, ?> m -> deduplicateMap((Map<String, Object>) m);
                case List<?> l -> deduplicateList((List<Object>) l);
                case null, default -> {}
            }
        }
    }

    private static int hashBytes(byte[] bytes, int off, int len) {
        long h = 0x9E3779B97F4A7C15L * len;
        int i = 0;
        for (; i + 8 <= len; i += 8) {
            long word = (long) LONG_LE.get(bytes, off + i);
            h = (h ^ word) * 0x9E3779B97F4A7C15L;
        }
        for (; i < len; i++) {
            h = (h ^ (bytes[off + i] & 0xFFL)) * 0xBF58476D1CE4E5B9L;
        }
        return (int) (h ^ (h >>> 32));
    }

    private static int hashByteBuf(ByteBuf buffer, int readerIndex, int len) {
        long h = 0x9E3779B97F4A7C15L * len;
        int i = 0;
        for (; i + 8 <= len; i += 8) {
            long word = buffer.getLongLE(readerIndex + i);
            h = (h ^ word) * 0x9E3779B97F4A7C15L;
        }
        for (; i < len; i++) {
            h = (h ^ (buffer.getByte(readerIndex + i) & 0xFFL)) * 0xBF58476D1CE4E5B9L;
        }
        return (int) (h ^ (h >>> 32));
    }

    private static boolean equalsChars(StringBuilder sb, String cached, int len) {
        for (int i = 0; i < len; i++) {
            if (sb.charAt(i) != cached.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static boolean equalsChars(char[] chars, String cached, int len) {
        for (int i = 0; i < len; i++) {
            if (chars[i] != cached.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static boolean equalsByteBuf(ByteBuf buffer, int readerIndex, byte[] cached) {
        for (int i = 0; i < cached.length; i++) {
            if (buffer.getByte(readerIndex + i) != cached[i]) {
                return false;
            }
        }
        return true;
    }

    private static final class ByteEntry {
        final byte[] bytes;
        final String value;
        final int hash;
        final boolean iso88591;

        ByteEntry(byte[] bytes, String value, int hash, boolean iso88591) {
            this.bytes = bytes;
            this.value = value;
            this.hash = hash;
            this.iso88591 = iso88591;
        }
    }
}
