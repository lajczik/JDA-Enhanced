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

package net.dv8tion.jda.api.utils.data.etf;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.objects.Object2ObjectArrayMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.dv8tion.jda.internal.utils.JDALogger;
import net.dv8tion.jda.internal.utils.json.*;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

import static net.dv8tion.jda.api.utils.data.etf.ExTermTag.*;

/**
 * Decodes an ETF encoded payload to a java object representation.
 *
 * @see #unpack(ByteBuf)
 * @see #unpackMap(ByteBuf)
 * @see #unpackList(ByteBuf)
 * @see #unpack(ByteBuffer)
 * @see #unpackMap(ByteBuffer)
 * @see #unpackList(ByteBuffer)
 */
public class ExTermDecoder {
    private static final Logger log = JDALogger.getLog(ExTermDecoder.class);
    private static final VarHandle LONG_LE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT_LE = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final ThreadLocal<byte[]> DIRECT_STRING_SCRATCH = ThreadLocal.withInitial(() -> new byte[256]);
    private static final int SMALL_MAP_ARRAY_THRESHOLD = 6;
    private static final int BINARY_DEDUP_MAX_LEN = 64;
    private static final int ATOM_BUCKETS = 2048;
    private static final int ATOM_CACHE_MASK = ATOM_BUCKETS - 1;
    private static final int ATOM_CACHE_MAX_LEN = 48;
    private static final AtomEntry[] ATOM_CACHE = new AtomEntry[ATOM_BUCKETS << 1];
    private static final int LAZY_BYTEBUF_THRESHOLD = 4096;
    private static final int MAX_DIRECT_INFLATE_SIZE = 64 * 1024 * 1024;
    private static final int MAX_DEPTH = 1024;
    private static final int LAZY_SLICE_MIN_BYTES = 192;

    private static final int INT_IDLE = 'i' | ('d' << 8) | ('l' << 16) | ('e' << 24);
    private static final int INT_ZERO4 = '0' | ('0' << 8) | ('0' << 16) | ('0' << 24);
    private static final int INT_ONLI = 'o' | ('n' << 8) | ('l' << 16) | ('i' << 24);
    private static final int INT_MOBI = 'm' | ('o' << 8) | ('b' << 16) | ('i' << 24);
    private static final int INT_CUST = 'c' | ('u' << 8) | ('s' << 16) | ('t' << 24);
    private static final int INT_OFFL = 'o' | ('f' << 8) | ('f' << 16) | ('l' << 24);
    private static final int INT_DESK = 'd' | ('e' << 8) | ('s' << 16) | ('k' << 24);
    private static final int INT_DEFA = 'd' | ('e' << 8) | ('f' << 16) | ('a' << 24);
    private static final int INT_PLAY = 'p' | ('l' << 8) | ('a' << 16) | ('y' << 24);
    private static final long LONG_WATCHING = pack8('w', 'a', 't', 'c', 'h', 'i', 'n', 'g');
    private static final long LONG_INVISIBL = pack8('i', 'n', 'v', 'i', 's', 'i', 'b', 'l');
    private static final long LONG_LISTENIN = pack8('l', 'i', 's', 't', 'e', 'n', 'i', 'n');
    private static final long LONG_STREAMIN = pack8('s', 't', 'r', 'e', 'a', 'm', 'i', 'n');
    private static final long LONG_COMPETIN = pack8('c', 'o', 'm', 'p', 'e', 't', 'i', 'n');

    private static long pack8(char c0, char c1, char c2, char c3, char c4, char c5, char c6, char c7) {
        return (long) c0
                | ((long) c1 << 8)
                | ((long) c2 << 16)
                | ((long) c3 << 24)
                | ((long) c4 << 32)
                | ((long) c5 << 40)
                | ((long) c6 << 48)
                | ((long) c7 << 56);
    }

    private static final ThreadLocal<Inflater> INFLATER_CACHE = ThreadLocal.withInitial(Inflater::new);
    private static final LazySliceDecoder LAZY_DECODER = new LazySliceDecoder() {
        @Nonnull
        @Override
        public Map<String, Object> decodeObject(
                @Nullable byte[] bytes, @Nullable String str, int offset, int length, boolean deduplicateStrings) {
            ByteArrayCursor cur = new ByteArrayCursor(bytes, offset + 1, offset + length);
            return cur.unpackMap(deduplicateStrings, true, 0);
        }

        @Nonnull
        @Override
        public List<Object> decodeArray(
                @Nullable byte[] bytes, @Nullable String str, int offset, int length, boolean deduplicateStrings) {
            ByteArrayCursor cur = new ByteArrayCursor(bytes, offset + 1, offset + length);
            return cur.unpackList(deduplicateStrings, true, 0);
        }
    };
    private static volatile boolean lazyParsing;

    private static long packWord(byte[] b, int off, int len) {
        if (off + 8 <= b.length) {
            long mask = -1L >>> ((8 - len) << 3);
            return (long) LONG_LE.get(b, off) & mask;
        }
        long w = 0L;
        for (int i = 0; i < len; i++) {
            w |= (b[off + i] & 0xFFL) << (i << 3);
        }
        return w;
    }

    private static int hashBytesSwar(byte[] b, int off, int len) {
        long h = 0x9E3779B97F4A7C15L * len;
        int i = 0;
        for (; i + 8 <= len; i += 8) {
            long word = (long) LONG_LE.get(b, off + i);
            h = (h ^ word) * 0x9E3779B97F4A7C15L;
        }
        for (; i < len; i++) {
            h = (h ^ (b[off + i] & 0xFFL)) * 0xBF58476D1CE4E5B9L;
        }
        return (int) (h ^ (h >>> 32));
    }

    @Nullable
    private static String matchCommonBinary(byte[] b, int off, int len) {
        return switch (len) {
            case 1 -> b[off] == '0' ? "0" : null;
            case 3 -> {
                byte b0 = b[off], b1 = b[off + 1], b2 = b[off + 2];
                if (b0 == 'd' && b1 == 'n' && b2 == 'd') yield "dnd";
                if (b0 == 'w' && b1 == 'e' && b2 == 'b') yield "web";
                yield null;
            }
            case 4 -> {
                int w = (int) INT_LE.get(b, off);
                if (w == INT_IDLE) yield "idle";
                if (w == INT_ZERO4) yield "0000";
                yield null;
            }
            case 6 -> {
                int w = (int) INT_LE.get(b, off);
                byte b4 = b[off + 4], b5 = b[off + 5];
                if (w == INT_ONLI && b4 == 'n' && b5 == 'e') yield "online";
                if (w == INT_MOBI && b4 == 'l' && b5 == 'e') yield "mobile";
                if (w == INT_CUST && b4 == 'o' && b5 == 'm') yield "custom";
                yield null;
            }
            case 7 -> {
                int w = (int) INT_LE.get(b, off);
                byte b4 = b[off + 4], b5 = b[off + 5], b6 = b[off + 6];
                if (w == INT_OFFL && b4 == 'i' && b5 == 'n' && b6 == 'e') yield "offline";
                if (w == INT_DESK && b4 == 't' && b5 == 'o' && b6 == 'p') yield "desktop";
                if (w == INT_DEFA && b4 == 'u' && b5 == 'l' && b6 == 't') yield "default";
                if (w == INT_PLAY && b4 == 'i' && b5 == 'n' && b6 == 'g') yield "playing";
                yield null;
            }
            case 8 -> (long) LONG_LE.get(b, off) == LONG_WATCHING ? "watching" : null;
            case 9 -> {
                long w = (long) LONG_LE.get(b, off);
                byte last = b[off + 8];
                if (w == LONG_INVISIBL && last == 'e') yield "invisible";
                if (w == LONG_LISTENIN && last == 'g') yield "listening";
                if (w == LONG_STREAMIN && last == 'g') yield "streaming";
                if (w == LONG_COMPETIN && last == 'g') yield "competing";
                yield null;
            }
            default -> null;
        };
    }

    private static String lookupOrCacheAtom(byte[] b, int off, int len, Charset charset, boolean canonical) {
        if (len == 0) {
            return "";
        }
        if (len > ATOM_CACHE_MAX_LEN) {
            String v = new String(b, off, len, charset);
            return canonical ? v.intern() : v;
        }
        boolean iso88591;
        if (StandardCharsets.UTF_8.equals(charset)) {
            iso88591 = false;
        } else if (StandardCharsets.ISO_8859_1.equals(charset)) {
            iso88591 = true;
        } else {
            return new String(b, off, len, charset);
        }
        if (len <= 16) {
            long w0 = len <= 8 ? packWord(b, off, len) : (long) LONG_LE.get(b, off);
            long w1 = len <= 8 ? 0L : packWord(b, off + 8, len - 8);
            long mix = (w0 * 0x9E3779B97F4A7C15L) ^ ((w1 ^ len) * 0xBF58476D1CE4E5B9L);
            int hash = (int) (mix ^ (mix >>> 32));
            int idx = ((hash ^ (hash >>> 16)) & ATOM_CACHE_MASK) << 1;
            AtomEntry slot0 = ATOM_CACHE[idx];
            if (slot0 != null && slot0.len == len && slot0.iso88591 == iso88591 && slot0.w0 == w0 && slot0.w1 == w1) {
                return slot0.value;
            }
            AtomEntry slot1 = ATOM_CACHE[idx + 1];
            if (slot1 != null && slot1.len == len && slot1.iso88591 == iso88591 && slot1.w0 == w0 && slot1.w1 == w1) {
                ATOM_CACHE[idx + 1] = slot0;
                ATOM_CACHE[idx] = slot1;
                return slot1.value;
            }
            String value = new String(b, off, len, charset);
            if (canonical) {
                value = value.intern();
            }
            ATOM_CACHE[idx + 1] = slot0;
            ATOM_CACHE[idx] = new AtomEntry(w0, w1, len, hash, iso88591, null, value);
            return value;
        }
        int hash = hashBytesSwar(b, off, len);
        int idx = ((hash ^ (hash >>> 16)) & ATOM_CACHE_MASK) << 1;
        AtomEntry slot0 = ATOM_CACHE[idx];
        if (slot0 != null
                && slot0.hash == hash
                && slot0.len == len
                && slot0.iso88591 == iso88591
                && slot0.bytes != null
                && Arrays.equals(b, off, off + len, slot0.bytes, 0, len)) {
            return slot0.value;
        }
        AtomEntry slot1 = ATOM_CACHE[idx + 1];
        if (slot1 != null
                && slot1.hash == hash
                && slot1.len == len
                && slot1.iso88591 == iso88591
                && slot1.bytes != null
                && Arrays.equals(b, off, off + len, slot1.bytes, 0, len)) {
            ATOM_CACHE[idx + 1] = slot0;
            ATOM_CACHE[idx] = slot1;
            return slot1.value;
        }
        String value = new String(b, off, len, charset);
        if (canonical) {
            value = value.intern();
        }
        ATOM_CACHE[idx + 1] = slot0;
        ATOM_CACHE[idx] = new AtomEntry(0L, 0L, len, hash, iso88591, Arrays.copyOfRange(b, off, off + len), value);
        return value;
    }

    /**
     * Returns whether lazy ETF decoding is enabled by default.
     *
     * @return True if lazy ETF decoding is enabled by default
     */
    public static boolean isLazyParsing() {
        return lazyParsing;
    }

    /**
     * Enables or disables lazy ETF decoding by default.
     *
     * @param lazy True to enable lazy decoding for nested ETF containers, false to decode eagerly
     */
    public static void setLazyParsing(boolean lazy) {
        lazyParsing = lazy;
    }

    /**
     * Unpacks the provided term into a java object.
     *
     * @param  buffer
     *         The {@link ByteBuf} containing the encoded term
     *
     * @throws IllegalArgumentException
     *         If the buffer does not start with the version byte {@code 131} or contains an unsupported tag
     *
     * @return The java object
     */
    @Nonnull
    public static Object unpack(@Nonnull ByteBuf buffer) {
        return unpack(buffer, !StringDeduplicator.isJvmStringDeduplicationEnabled(), lazyParsing);
    }

    /**
     * Unpacks the provided term into a java object.
     *
     * @param  buffer
     *         The {@link ByteBuf} containing the encoded term
     * @param  deduplicateStrings
     *         Whether to intern/deduplicate parsed strings
     *
     * @throws IllegalArgumentException
     *         If the buffer does not start with the version byte {@code 131} or contains an unsupported tag
     *
     * @return The java object
     */
    @Nonnull
    public static Object unpack(@Nonnull ByteBuf buffer, boolean deduplicateStrings) {
        return unpack(buffer, deduplicateStrings, lazyParsing);
    }

    /**
     * Unpacks the provided term into a java object.
     *
     * @param buffer The {@link ByteBuf} containing the encoded term
     * @param deduplicateStrings Whether to intern/deduplicate parsed strings
     * @param lazy Whether to lazily decode nested map and list containers
     * @return The java object
     * @throws IllegalArgumentException If the buffer does not start with the version byte {@code 131} or contains an unsupported tag
     */
    @Nonnull
    public static Object unpack(@Nonnull ByteBuf buffer, boolean deduplicateStrings, boolean lazy) {
        deduplicateStrings = StringDeduplicator.resolveExplicitOption(deduplicateStrings, log);
        if (!buffer.isReadable()) {
            throw new IllegalArgumentException("Unexpected end of ETF payload");
        }
        if (buffer.readByte() != -125) {
            throw new IllegalArgumentException("Failed header check");
        }
        int readable = buffer.readableBytes();
        if (readable <= 0) {
            throw new IllegalArgumentException("Unexpected end of ETF payload");
        }
        byte tag = buffer.getByte(buffer.readerIndex());
        if (tag == COMPRESSED) {
            buffer.readByte();
            return unpackCompressed(buffer, deduplicateStrings, lazy);
        }
        if (lazy && readable >= LAZY_BYTEBUF_THRESHOLD && (tag == MAP || tag == LIST)) {
            byte[] owned = new byte[readable];
            buffer.readBytes(owned);
            return new ByteArrayCursor(owned, 0, owned.length).unpack0(deduplicateStrings, true, 0);
        }
        if (buffer.hasArray()) {
            int start = buffer.readerIndex();
            int base = buffer.arrayOffset() + start;
            ByteArrayCursor cursor = new ByteArrayCursor(buffer.array(), base, base + readable);
            Object result = cursor.unpack0(deduplicateStrings, false, 0);
            buffer.readerIndex(start + (cursor.pos - base));
            return result;
        }
        return unpack0(buffer, deduplicateStrings, lazy);
    }

    /**
     * Unpacks the provided term into a java {@link Map}.
     *
     * @param  buffer
     *         The {@link ByteBuf} containing the encoded term
     *
     * @throws IllegalArgumentException
     *         If the buffer does not start with a Map term, does not have the right version byte, or the format includes an unsupported tag
     *
     * @return The parsed {@link Map} instance
     */
    @Nonnull
    public static Map<String, Object> unpackMap(@Nonnull ByteBuf buffer) {
        return unpackMap(buffer, !StringDeduplicator.isJvmStringDeduplicationEnabled(), lazyParsing);
    }

    /**
     * Unpacks the provided term into a java {@link Map}.
     *
     * @param  buffer
     *         The {@link ByteBuf} containing the encoded term
     * @param  deduplicateStrings
     *         Whether to intern/deduplicate parsed strings
     *
     * @throws IllegalArgumentException
     *         If the buffer does not start with a Map term, does not have the right version byte, or the format includes an unsupported tag
     *
     * @return The parsed {@link Map} instance
     */
    @Nonnull
    public static Map<String, Object> unpackMap(@Nonnull ByteBuf buffer, boolean deduplicateStrings) {
        return unpackMap(buffer, deduplicateStrings, lazyParsing);
    }

    /**
     * Unpacks the provided term into a java {@link Map}.
     *
     * @param buffer The {@link ByteBuf} containing the encoded term
     * @param deduplicateStrings Whether to intern/deduplicate parsed strings
     * @param lazy Whether to lazily decode nested map and list containers
     * @return The parsed {@link Map} instance
     * @throws IllegalArgumentException If the buffer does not start with a Map term, does not have the right version byte, or the format includes an unsupported tag
     */
    @Nonnull
    @SuppressWarnings("unchecked")
    public static Map<String, Object> unpackMap(@Nonnull ByteBuf buffer, boolean deduplicateStrings, boolean lazy) {
        if (buffer.readableBytes() < 2) {
            throw new IllegalArgumentException("Truncated ETF header");
        }
        byte tag = buffer.getByte(buffer.readerIndex() + 1);
        if (tag != MAP && tag != COMPRESSED) {
            throw new IllegalArgumentException("Cannot unpack map from tag " + tag);
        }
        Object unpacked = unpack(buffer, deduplicateStrings, lazy);
        if (!(unpacked instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Cannot unpack map from compressed payload");
        }
        return (Map<String, Object>) map;
    }

    /**
     * Unpacks the provided term into a java {@link List}.
     *
     * @param  buffer
     *         The {@link ByteBuf} containing the encoded term
     *
     * @throws IllegalArgumentException
     *         If the buffer does not start with a List or NIL term, does not have the right version byte, or the format includes an unsupported tag
     *
     * @return The parsed {@link List} instance
     */
    @Nonnull
    public static List<Object> unpackList(@Nonnull ByteBuf buffer) {
        return unpackList(buffer, !StringDeduplicator.isJvmStringDeduplicationEnabled(), lazyParsing);
    }

    /**
     * Unpacks the provided term into a java {@link List}.
     *
     * @param  buffer
     *         The {@link ByteBuf} containing the encoded term
     * @param  deduplicateStrings
     *         Whether to intern/deduplicate parsed strings
     *
     * @throws IllegalArgumentException
     *         If the buffer does not start with a List or NIL term, does not have the right version byte, or the format includes an unsupported tag
     *
     * @return The parsed {@link List} instance
     */
    @Nonnull
    public static List<Object> unpackList(@Nonnull ByteBuf buffer, boolean deduplicateStrings) {
        return unpackList(buffer, deduplicateStrings, lazyParsing);
    }

    /**
     * Unpacks the provided term into a java {@link List}.
     *
     * @param  buffer
     *         The {@link ByteBuf} containing the encoded term
     * @param  deduplicateStrings
     *         Whether to intern/deduplicate parsed strings
     * @param  lazy
     *         Whether to lazily decode nested map and list containers
     *
     * @throws IllegalArgumentException
     *         If the buffer does not start with a List or NIL term, does not have the right version byte, or the format includes an unsupported tag
     *
     * @return The parsed {@link List} instance
     */
    @Nonnull
    @SuppressWarnings("unchecked")
    public static List<Object> unpackList(@Nonnull ByteBuf buffer, boolean deduplicateStrings, boolean lazy) {
        if (buffer.readableBytes() < 2) {
            throw new IllegalArgumentException("Truncated ETF header");
        }
        byte tag = buffer.getByte(buffer.readerIndex() + 1);
        if (tag != LIST && tag != NIL && tag != COMPRESSED) {
            throw new IllegalArgumentException("Cannot unpack list from tag " + tag);
        }
        Object unpacked = unpack(buffer, deduplicateStrings, lazy);
        if (!(unpacked instanceof List<?> list)) {
            throw new IllegalArgumentException("Cannot unpack list from compressed payload");
        }
        return (List<Object>) list;
    }

    /**
     * Unpacks the provided term into a java object.
     *
     * @param  buffer
     *         The {@link ByteBuffer} containing the encoded term
     *
     * @throws IllegalArgumentException
     *         If the buffer does not start with the version byte {@code 131} or contains an unsupported tag
     *
     * @return The java object
     */
    @Nonnull
    public static Object unpack(@Nonnull ByteBuffer buffer) {
        return unpack(buffer, !StringDeduplicator.isJvmStringDeduplicationEnabled(), lazyParsing);
    }

    /**
     * Unpacks the provided term into a java object.
     *
     * @param  buffer
     *         The {@link ByteBuffer} containing the encoded term
     * @param  deduplicateStrings
     *         Whether to intern/deduplicate parsed strings
     *
     * @throws IllegalArgumentException
     *         If the buffer does not start with the version byte {@code 131} or contains an unsupported tag
     *
     * @return The java object
     */
    @Nonnull
    public static Object unpack(@Nonnull ByteBuffer buffer, boolean deduplicateStrings) {
        return unpack(buffer, deduplicateStrings, lazyParsing);
    }

    /**
     * Unpacks the provided term into a java object.
     *
     * @param  buffer
     *         The {@link ByteBuffer} containing the encoded term
     * @param  deduplicateStrings
     *         Whether to intern/deduplicate parsed strings
     * @param  lazy
     *         Whether to lazily decode nested map and list containers
     *
     * @throws IllegalArgumentException
     *         If the buffer does not start with the version byte {@code 131} or contains an unsupported tag
     *
     * @return The java object
     */
    @Nonnull
    public static Object unpack(@Nonnull ByteBuffer buffer, boolean deduplicateStrings, boolean lazy) {
        deduplicateStrings = StringDeduplicator.resolveExplicitOption(deduplicateStrings, log);
        if (buffer.hasArray()) {
            byte[] arr = buffer.array();
            int off = buffer.arrayOffset() + buffer.position();
            int end = buffer.arrayOffset() + buffer.limit();
            if (off >= end || arr[off] != -125) {
                throw new IllegalArgumentException("Failed header check");
            }
            return new ByteArrayCursor(arr, off + 1, end).unpack0(deduplicateStrings, lazy, 0);
        }
        return unpack(Unpooled.wrappedBuffer(buffer), deduplicateStrings, lazy);
    }

    /**
     * Unpacks the provided term into a java {@link Map}.
     *
     * @param  buffer
     *         The {@link ByteBuffer} containing the encoded term
     *
     * @throws IllegalArgumentException
     *         If the buffer does not start with a Map term, does not have the right version byte, or the format includes an unsupported tag
     *
     * @return The parsed {@link Map} instance
     */
    @Nonnull
    public static Map<String, Object> unpackMap(@Nonnull ByteBuffer buffer) {
        return unpackMap(buffer, !StringDeduplicator.isJvmStringDeduplicationEnabled(), lazyParsing);
    }

    /**
     * Unpacks the provided term into a java {@link Map}.
     *
     * @param  buffer
     *         The {@link ByteBuffer} containing the encoded term
     * @param  deduplicateStrings
     *         Whether to intern/deduplicate parsed strings
     *
     * @throws IllegalArgumentException
     *         If the buffer does not start with a Map term, does not have the right version byte, or the format includes an unsupported tag
     *
     * @return The parsed {@link Map} instance
     */
    @Nonnull
    public static Map<String, Object> unpackMap(@Nonnull ByteBuffer buffer, boolean deduplicateStrings) {
        return unpackMap(buffer, deduplicateStrings, lazyParsing);
    }

    /**
     * Unpacks the provided term into a java {@link Map}.
     *
     * @param  buffer
     *         The {@link ByteBuffer} containing the encoded term
     * @param  deduplicateStrings
     *         Whether to intern/deduplicate parsed strings
     * @param  lazy
     *         Whether to lazily decode nested map and list containers
     *
     * @throws IllegalArgumentException
     *         If the buffer does not start with a Map term, does not have the right version byte, or the format includes an unsupported tag
     *
     * @return The parsed {@link Map} instance
     */
    @Nonnull
    @SuppressWarnings("unchecked")
    public static Map<String, Object> unpackMap(@Nonnull ByteBuffer buffer, boolean deduplicateStrings, boolean lazy) {
        deduplicateStrings = StringDeduplicator.resolveExplicitOption(deduplicateStrings, log);
        if (buffer.hasArray()) {
            byte[] arr = buffer.array();
            int off = buffer.arrayOffset() + buffer.position();
            int end = buffer.arrayOffset() + buffer.limit();
            if (off + 1 >= end) {
                throw new IllegalArgumentException("Truncated ETF header");
            }
            byte tag = arr[off + 1];
            if (tag != MAP && tag != COMPRESSED) {
                throw new IllegalArgumentException("Cannot unpack map from tag " + tag);
            }
            if (arr[off] != -125) {
                throw new IllegalArgumentException("Failed header check");
            }
            Object unpacked = new ByteArrayCursor(arr, off + 1, end).unpack0(deduplicateStrings, lazy, 0);
            if (!(unpacked instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException("Cannot unpack map from compressed payload");
            }
            return (Map<String, Object>) map;
        }
        return unpackMap(Unpooled.wrappedBuffer(buffer), deduplicateStrings, lazy);
    }

    /**
     * Unpacks the provided term into a java {@link List}.
     *
     * @param  buffer
     *         The {@link ByteBuffer} containing the encoded term
     *
     * @throws IllegalArgumentException
     *         If the buffer does not start with a List or NIL term, does not have the right version byte, or the format includes an unsupported tag
     *
     * @return The parsed {@link List} instance
     */
    @Nonnull
    public static List<Object> unpackList(@Nonnull ByteBuffer buffer) {
        return unpackList(buffer, !StringDeduplicator.isJvmStringDeduplicationEnabled(), lazyParsing);
    }

    /**
     * Unpacks the provided term into a java {@link List}.
     *
     * @param  buffer
     *         The {@link ByteBuffer} containing the encoded term
     * @param  deduplicateStrings
     *         Whether to intern/deduplicate parsed strings
     *
     * @throws IllegalArgumentException
     *         If the buffer does not start with a List or NIL term, does not have the right version byte, or the format includes an unsupported tag
     *
     * @return The parsed {@link List} instance
     */
    @Nonnull
    public static List<Object> unpackList(@Nonnull ByteBuffer buffer, boolean deduplicateStrings) {
        return unpackList(buffer, deduplicateStrings, lazyParsing);
    }

    /**
     * Unpacks the provided term into a java {@link List}.
     *
     * @param  buffer
     *         The {@link ByteBuffer} containing the encoded term
     * @param  deduplicateStrings
     *         Whether to intern/deduplicate parsed strings
     * @param  lazy
     *         Whether to lazily decode nested map and list containers
     *
     * @throws IllegalArgumentException
     *         If the buffer does not start with a List or NIL term, does not have the right version byte, or the format includes an unsupported tag
     *
     * @return The parsed {@link List} instance
     */
    @Nonnull
    @SuppressWarnings("unchecked")
    public static List<Object> unpackList(@Nonnull ByteBuffer buffer, boolean deduplicateStrings, boolean lazy) {
        deduplicateStrings = StringDeduplicator.resolveExplicitOption(deduplicateStrings, log);
        if (buffer.hasArray()) {
            byte[] arr = buffer.array();
            int off = buffer.arrayOffset() + buffer.position();
            int end = buffer.arrayOffset() + buffer.limit();
            if (off + 1 >= end) {
                throw new IllegalArgumentException("Truncated ETF header");
            }
            byte tag = arr[off + 1];
            if (tag != LIST && tag != NIL && tag != COMPRESSED) {
                throw new IllegalArgumentException("Cannot unpack list from tag " + tag);
            }
            if (arr[off] != -125) {
                throw new IllegalArgumentException("Failed header check");
            }
            Object unpacked = new ByteArrayCursor(arr, off + 1, end).unpack0(deduplicateStrings, lazy, 0);
            if (!(unpacked instanceof List<?> list)) {
                throw new IllegalArgumentException("Cannot unpack list from compressed payload");
            }
            return (List<Object>) list;
        }
        return unpackList(Unpooled.wrappedBuffer(buffer), deduplicateStrings, lazy);
    }

    private static Object unpack0(@Nonnull ByteBuf buffer, boolean deduplicateStrings, boolean lazy) {
        int tag = buffer.readByte();
        return switch (tag) {
            case COMPRESSED -> unpackCompressed(buffer, deduplicateStrings, lazy);
            case SMALL_INT -> unpackSmallInt(buffer);
            case SMALL_BIGINT -> unpackSmallBigint(buffer);
            case INT -> unpackInt(buffer);
            case FLOAT -> unpackOldFloat(buffer);
            case NEW_FLOAT -> unpackFloat(buffer);
            case SMALL_ATOM_UTF8 -> unpackSmallAtom(buffer, StandardCharsets.UTF_8, deduplicateStrings);
            case SMALL_ATOM -> unpackSmallAtom(buffer, StandardCharsets.ISO_8859_1, deduplicateStrings);
            case ATOM_UTF8 -> unpackAtom(buffer, StandardCharsets.UTF_8, deduplicateStrings);
            case ATOM -> unpackAtom(buffer, StandardCharsets.ISO_8859_1, deduplicateStrings);
            case MAP -> unpackMap0(buffer, deduplicateStrings, lazy);
            case LIST -> unpackList0(buffer, deduplicateStrings, lazy);
            case NIL -> new ObjectArrayList<>(0);
            case STRING -> unpackString(buffer);
            case BINARY -> unpackBinary(buffer, deduplicateStrings);
            default -> throw new IllegalArgumentException("Unknown tag " + tag);
        };
    }

    private static Object unpackCompressed(@Nonnull ByteBuf buffer, boolean deduplicateStrings, boolean lazy) {
        int size = buffer.readInt();
        if (size < 0 || size > MAX_DIRECT_INFLATE_SIZE) {
            throw new IllegalArgumentException(
                    "Compressed ETF payload uncompressed size exceeds limit: " + Integer.toUnsignedString(size));
        }
        int remaining = buffer.readableBytes();
        int startIdx = buffer.readerIndex();
        int initialCap = Math.min(size, Math.max(4096, Math.min(remaining, MAX_DIRECT_INFLATE_SIZE / 4) * 4));
        byte[] out = new byte[Math.min(size, initialCap)];
        boolean virtual = Thread.currentThread().isVirtual();
        Inflater inflater = virtual ? new Inflater() : INFLATER_CACHE.get();
        try {
            if (buffer.hasArray()) {
                inflater.setInput(buffer.array(), buffer.arrayOffset() + startIdx, remaining);
            } else if (buffer.nioBufferCount() == 1) {
                inflater.setInput(buffer.nioBuffer());
            } else {
                byte[] compressed = new byte[remaining];
                buffer.getBytes(startIdx, compressed);
                inflater.setInput(compressed);
            }
            int written = 0;
            while (written < size && !inflater.finished()) {
                if (written == out.length) {
                    int nextLen = (int) Math.min(size, Math.max((long) out.length * 2L, written + 4096L));
                    out = Arrays.copyOf(out, nextLen);
                }
                int count = inflater.inflate(out, written, out.length - written);
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        break;
                    }
                }
                written += count;
            }
            if (written != size) {
                throw new IllegalArgumentException(
                        "Truncated compressed ETF payload: expected " + size + ", got " + written);
            }
            buffer.readerIndex(startIdx + Math.toIntExact(inflater.getBytesRead()));
            return new ByteArrayCursor(out, 0, written)
                    .unpack0(deduplicateStrings, lazy && written >= LAZY_BYTEBUF_THRESHOLD, 0);
        } catch (DataFormatException e) {
            throw new UncheckedIOException(new IOException(e));
        } finally {
            if (virtual) {
                inflater.end();
            } else {
                inflater.reset();
            }
        }
    }

    private static Map<String, Object> newDecodedMap(int arity) {
        if (arity == 0) {
            return new Object2ObjectArrayMap<>();
        }
        return arity <= SMALL_MAP_ARRAY_THRESHOLD
                ? new Object2ObjectArrayMap<>(arity)
                : new Object2ObjectOpenHashMap<>(arity);
    }

    private static double unpackOldFloat(@Nonnull ByteBuf buffer) {
        String bytes = buffer.readCharSequence(31, StandardCharsets.ISO_8859_1).toString();
        return Double.parseDouble(bytes);
    }

    private static double unpackFloat(@Nonnull ByteBuf buffer) {
        return buffer.readDouble();
    }

    private static long unpackSmallBigint(@Nonnull ByteBuf buffer) {
        int arity = buffer.readUnsignedByte();
        int sign = buffer.readUnsignedByte();
        if (arity == 8) {
            long sum = buffer.readLongLE();
            return sign == 0 ? sum : -sum;
        }
        if (arity == 4) {
            long sum = buffer.readUnsignedIntLE();
            return sign == 0 ? sum : -sum;
        }
        long sum = 0;
        long offset = 0;
        while (arity-- > 0) {
            sum += ((long) buffer.readUnsignedByte()) << offset;
            offset += 8;
        }

        return sign == 0 ? sum : -sum;
    }

    private static int unpackSmallInt(@Nonnull ByteBuf buffer) {
        return buffer.readUnsignedByte();
    }

    private static int unpackInt(@Nonnull ByteBuf buffer) {
        return buffer.readInt();
    }

    private static List<Object> unpackString(@Nonnull ByteBuf buffer) {
        int length = buffer.readUnsignedShort();
        byte[] bytes = new byte[length];
        buffer.readBytes(bytes);
        return new CompactByteList(bytes, length);
    }

    private static byte[] acquireDirectStringScratch(int length) {
        return Thread.currentThread().isVirtual() ? new byte[length] : DIRECT_STRING_SCRATCH.get();
    }

    private static String readString(@Nonnull ByteBuf buffer, int length, @Nonnull Charset charset) {
        if (length == 0) {
            return "";
        }
        if (length <= 256) {
            byte[] tmp = acquireDirectStringScratch(length);
            buffer.readBytes(tmp, 0, length);
            return new String(tmp, 0, length, charset);
        }
        String value = buffer.toString(buffer.readerIndex(), length, charset);
        buffer.skipBytes(length);
        return value;
    }

    private static String unpackBinary(@Nonnull ByteBuf buffer, boolean deduplicateStrings) {
        int length = buffer.readInt();
        if (length == 0) {
            return "";
        }
        int readerIndex = buffer.readerIndex();
        if (deduplicateStrings && length <= BINARY_DEDUP_MAX_LEN) {
            String str = StringDeduplicator.intern(
                    buffer, readerIndex, length, StandardCharsets.UTF_8, BINARY_DEDUP_MAX_LEN);
            buffer.skipBytes(length);
            return str;
        }
        return readString(buffer, length, StandardCharsets.UTF_8);
    }

    private static Object unpackAtom(
            @Nonnull ByteBuf buffer, @Nonnull Charset charset, int length, boolean deduplicateStrings) {
        int readerIndex = buffer.readerIndex();
        if (length == 3
                && buffer.getByte(readerIndex) == 'n'
                && buffer.getByte(readerIndex + 1) == 'i'
                && buffer.getByte(readerIndex + 2) == 'l') {
            buffer.skipBytes(3);
            return null;
        } else if (length == 4
                && buffer.getByte(readerIndex) == 't'
                && buffer.getByte(readerIndex + 1) == 'r'
                && buffer.getByte(readerIndex + 2) == 'u'
                && buffer.getByte(readerIndex + 3) == 'e') {
            buffer.skipBytes(4);
            return true;
        } else if (length == 5
                && buffer.getByte(readerIndex) == 'f'
                && buffer.getByte(readerIndex + 1) == 'a'
                && buffer.getByte(readerIndex + 2) == 'l'
                && buffer.getByte(readerIndex + 3) == 's'
                && buffer.getByte(readerIndex + 4) == 'e') {
            buffer.skipBytes(5);
            return false;
        }

        if (length <= ATOM_CACHE_MAX_LEN) {
            if (length == 0) {
                return "";
            }
            byte[] tmp = acquireDirectStringScratch(length);
            buffer.readBytes(tmp, 0, length);
            return lookupOrCacheAtom(tmp, 0, length, charset, deduplicateStrings);
        }
        if (deduplicateStrings) {
            String value = StringDeduplicator.intern(buffer, readerIndex, length, charset, 128);
            buffer.skipBytes(length);
            return value;
        }

        return readString(buffer, length, charset);
    }

    private static Object unpackSmallAtom(
            @Nonnull ByteBuf buffer, @Nonnull Charset charset, boolean deduplicateStrings) {
        int length = buffer.readUnsignedByte();
        return unpackAtom(buffer, charset, length, deduplicateStrings);
    }

    private static Object unpackAtom(@Nonnull ByteBuf buffer, @Nonnull Charset charset, boolean deduplicateStrings) {
        int length = buffer.readUnsignedShort();
        return unpackAtom(buffer, charset, length, deduplicateStrings);
    }

    private static void expectNilTail(@Nonnull ByteBuf buffer, boolean deduplicateStrings, boolean lazy) {
        Object tail = unpack0(buffer, deduplicateStrings, lazy);
        if (!Objects.equals(tail, List.of())) {
            throw new IllegalArgumentException("Unexpected tail " + tail);
        }
    }

    private static List<Object> finishList(
            @Nonnull ByteBuf buffer,
            @Nonnull List<Object> list,
            int remaining,
            boolean deduplicateStrings,
            boolean lazy) {
        while (remaining-- > 0) {
            list.add(unpack0(buffer, deduplicateStrings, lazy));
        }
        expectNilTail(buffer, deduplicateStrings, lazy);
        return list;
    }

    private static List<Object> unpackBigintList0(
            @Nonnull ByteBuf buffer, int length, boolean deduplicateStrings, boolean lazy) {
        long[] longs = new long[length];
        int count = 0;
        while (count < length && buffer.isReadable() && buffer.getByte(buffer.readerIndex()) == SMALL_BIGINT) {
            buffer.readByte();
            longs[count++] = unpackSmallBigint(buffer);
        }
        if (count == length) {
            expectNilTail(buffer, deduplicateStrings, lazy);
            return new CompactLongList(longs, length);
        }
        List<Object> list = new ObjectArrayList<>(length);
        for (int i = 0; i < count; i++) {
            list.add(longs[i]);
        }
        return finishList(buffer, list, length - count, deduplicateStrings, lazy);
    }

    private static List<Object> unpackIntList0(
            @Nonnull ByteBuf buffer, int length, boolean deduplicateStrings, boolean lazy) {
        int[] ints = new int[length];
        int count = 0;
        while (count < length && buffer.isReadable()) {
            byte nextTag = buffer.getByte(buffer.readerIndex());
            if (nextTag == INT) {
                buffer.readByte();
                ints[count++] = unpackInt(buffer);
            } else if (nextTag == SMALL_INT) {
                buffer.readByte();
                ints[count++] = unpackSmallInt(buffer);
            } else {
                break;
            }
        }
        if (count == length) {
            expectNilTail(buffer, deduplicateStrings, lazy);
            return new CompactIntList(ints, length);
        }
        List<Object> list = new ObjectArrayList<>(length);
        for (int i = 0; i < count; i++) {
            list.add(ints[i]);
        }
        return finishList(buffer, list, length - count, deduplicateStrings, lazy);
    }

    private static List<Object> unpackDoubleList0(
            @Nonnull ByteBuf buffer, int length, boolean deduplicateStrings, boolean lazy) {
        double[] doubles = new double[length];
        int count = 0;
        while (count < length && buffer.isReadable() && buffer.getByte(buffer.readerIndex()) == NEW_FLOAT) {
            buffer.readByte();
            doubles[count++] = unpackFloat(buffer);
        }
        if (count == length) {
            expectNilTail(buffer, deduplicateStrings, lazy);
            return new CompactDoubleList(doubles, length);
        }
        List<Object> list = new ObjectArrayList<>(length);
        for (int i = 0; i < count; i++) {
            list.add(doubles[i]);
        }
        return finishList(buffer, list, length - count, deduplicateStrings, lazy);
    }

    private static List<Object> unpackList0(@Nonnull ByteBuf buffer, boolean deduplicateStrings, boolean lazy) {
        int length = buffer.readInt();
        if (length < 0 || length > buffer.readableBytes()) {
            throw new IllegalArgumentException("Invalid list length " + length);
        }
        if (length == 0) {
            expectNilTail(buffer, deduplicateStrings, lazy);
            return new ObjectArrayList<>(0);
        }
        if (buffer.isReadable()) {
            return switch (buffer.getByte(buffer.readerIndex())) {
                case SMALL_BIGINT -> unpackBigintList0(buffer, length, deduplicateStrings, lazy);
                case INT, SMALL_INT -> unpackIntList0(buffer, length, deduplicateStrings, lazy);
                case NEW_FLOAT -> unpackDoubleList0(buffer, length, deduplicateStrings, lazy);
                default -> finishList(buffer, new ObjectArrayList<>(length), length, deduplicateStrings, lazy);
            };
        }
        return finishList(buffer, new ObjectArrayList<>(length), length, deduplicateStrings, lazy);
    }

    private static Map<String, Object> unpackMap0(@Nonnull ByteBuf buffer, boolean deduplicateStrings, boolean lazy) {
        int arity = buffer.readInt();
        if (arity < 0 || arity > buffer.readableBytes() / 2) {
            throw new IllegalArgumentException("Invalid map arity " + arity);
        }
        Map<String, Object> map = newDecodedMap(arity);
        while (arity-- > 0) {
            Object rawKey = unpack0(buffer, deduplicateStrings, lazy);
            String key = rawKey instanceof String s ? s : String.valueOf(rawKey);
            if (deduplicateStrings && !(rawKey instanceof String)) {
                key = StringDeduplicator.intern(key);
            }
            Object value = unpack0(buffer, deduplicateStrings, lazy);
            map.put(key, value);
        }
        return map;
    }

    private static final class AtomEntry {
        final long w0;
        final long w1;
        final int len;
        final int hash;
        final boolean iso88591;
        final byte[] bytes;
        final String value;

        AtomEntry(long w0, long w1, int len, int hash, boolean iso88591, byte[] bytes, String value) {
            this.w0 = w0;
            this.w1 = w1;
            this.len = len;
            this.hash = hash;
            this.iso88591 = iso88591;
            this.bytes = bytes;
            this.value = value;
        }
    }

    private static final class ByteArrayCursor {
        private static final ThreadLocal<byte[]> SKIP_INFLATE_SCRATCH = ThreadLocal.withInitial(() -> new byte[512]);
        private final byte[] b;
        private final int end;
        private int pos;

        ByteArrayCursor(byte[] b, int pos, int end) {
            this.b = b;
            this.pos = pos;
            this.end = end;
        }

        private void require(int needed) {
            if (needed < 0 || needed > end - pos) {
                throw new IllegalArgumentException("Unexpected end of ETF payload");
            }
        }

        private int readUnsignedByte() {
            require(1);
            return b[pos++] & 0xFF;
        }

        private int readUnsignedShort() {
            require(2);
            int v = ((b[pos] & 0xFF) << 8) | (b[pos + 1] & 0xFF);
            pos += 2;
            return v;
        }

        private int readIntBE() {
            require(4);
            int v = ((b[pos] & 0xFF) << 24)
                    | ((b[pos + 1] & 0xFF) << 16)
                    | ((b[pos + 2] & 0xFF) << 8)
                    | (b[pos + 3] & 0xFF);
            pos += 4;
            return v;
        }

        private long readLongBE() {
            require(8);
            long v = ((long) (b[pos] & 0xFF) << 56)
                    | ((long) (b[pos + 1] & 0xFF) << 48)
                    | ((long) (b[pos + 2] & 0xFF) << 40)
                    | ((long) (b[pos + 3] & 0xFF) << 32)
                    | ((long) (b[pos + 4] & 0xFF) << 24)
                    | ((long) (b[pos + 5] & 0xFF) << 16)
                    | ((long) (b[pos + 6] & 0xFF) << 8)
                    | (b[pos + 7] & 0xFF);
            pos += 8;
            return v;
        }

        Object unpack0(boolean deduplicateStrings, boolean lazyContainers, int depth) {
            if (depth >= MAX_DEPTH) {
                throw new IllegalArgumentException("Max ETF nesting depth exceeded");
            }
            require(1);
            int tag = b[pos++];
            return switch (tag) {
                case COMPRESSED -> {
                    ByteBuf wrapped = Unpooled.wrappedBuffer(b, pos, end - pos);
                    try {
                        Object unpacked = unpackCompressed(wrapped, deduplicateStrings, lazyContainers);
                        pos += wrapped.readerIndex();
                        yield unpacked;
                    } finally {
                        wrapped.release();
                    }
                }
                case SMALL_INT -> readUnsignedByte();
                case SMALL_BIGINT -> unpackSmallBigint();
                case INT -> readIntBE();
                case FLOAT -> unpackOldFloat();
                case NEW_FLOAT -> Double.longBitsToDouble(readLongBE());
                case SMALL_ATOM_UTF8 -> unpackAtom(StandardCharsets.UTF_8, readUnsignedByte(), deduplicateStrings);
                case SMALL_ATOM -> unpackAtom(StandardCharsets.ISO_8859_1, readUnsignedByte(), deduplicateStrings);
                case ATOM_UTF8 -> unpackAtom(StandardCharsets.UTF_8, readUnsignedShort(), deduplicateStrings);
                case ATOM -> unpackAtom(StandardCharsets.ISO_8859_1, readUnsignedShort(), deduplicateStrings);
                case MAP -> unpackMap(deduplicateStrings, lazyContainers, depth);
                case LIST -> unpackList(deduplicateStrings, lazyContainers, depth);
                case NIL -> new ObjectArrayList<>(0);
                case STRING -> unpackString();
                case BINARY -> unpackBinary(deduplicateStrings);
                default -> throw new IllegalArgumentException("Unknown tag " + tag);
            };
        }

        private String unpackMapKey(boolean deduplicateStrings, int depth) {
            require(1);
            byte tag = b[pos];
            return switch (tag) {
                case SMALL_ATOM_UTF8 -> {
                    pos++;
                    Object v = unpackAtom(StandardCharsets.UTF_8, readUnsignedByte(), deduplicateStrings);
                    yield v instanceof String s ? s : String.valueOf(v);
                }
                case ATOM_UTF8 -> {
                    pos++;
                    Object v = unpackAtom(StandardCharsets.UTF_8, readUnsignedShort(), deduplicateStrings);
                    yield v instanceof String s ? s : String.valueOf(v);
                }
                case SMALL_ATOM -> {
                    pos++;
                    Object v = unpackAtom(StandardCharsets.ISO_8859_1, readUnsignedByte(), deduplicateStrings);
                    yield v instanceof String s ? s : String.valueOf(v);
                }
                case ATOM -> {
                    pos++;
                    Object v = unpackAtom(StandardCharsets.ISO_8859_1, readUnsignedShort(), deduplicateStrings);
                    yield v instanceof String s ? s : String.valueOf(v);
                }
                case BINARY -> {
                    pos++;
                    int length = readIntBE();
                    if (length == 0) {
                        yield "";
                    }
                    require(length);
                    String k;
                    if (length <= ATOM_CACHE_MAX_LEN) {
                        k = lookupOrCacheAtom(b, pos, length, StandardCharsets.UTF_8, deduplicateStrings);
                    } else if (deduplicateStrings && length <= BINARY_DEDUP_MAX_LEN) {
                        k = StringDeduplicator.intern(b, pos, length, StandardCharsets.UTF_8, BINARY_DEDUP_MAX_LEN);
                    } else {
                        k = new String(b, pos, length, StandardCharsets.UTF_8);
                    }
                    pos += length;
                    yield k;
                }
                default -> {
                    Object rawKey = unpack0(deduplicateStrings, false, depth + 1);
                    String key = rawKey instanceof String s ? s : String.valueOf(rawKey);
                    if (deduplicateStrings && !(rawKey instanceof String)) {
                        key = StringDeduplicator.intern(key);
                    }
                    yield key;
                }
            };
        }

        @SuppressWarnings("ReferenceEquality")
        Map<String, Object> unpackMap(boolean deduplicateStrings, boolean lazyChildren, int depth) {
            int arity = readIntBE();
            if (arity < 0 || arity > (end - pos) / 2) {
                throw new IllegalArgumentException("Invalid map arity " + arity);
            }
            if (arity == 0) {
                return new Object2ObjectArrayMap<>();
            }
            if (arity <= SMALL_MAP_ARRAY_THRESHOLD) {
                Object[] keys = new Object[arity];
                Object[] vals = new Object[arity];
                int size = 0;
                for (int i = 0; i < arity; i++) {
                    String key = unpackMapKey(deduplicateStrings, depth);
                    Object value = unpackValue(deduplicateStrings, lazyChildren, depth + 1);
                    int existing = -1;
                    for (int j = 0; j < size; j++) {
                        if (key == keys[j] || key.equals(keys[j])) {
                            existing = j;
                            break;
                        }
                    }
                    if (existing >= 0) {
                        vals[existing] = value;
                    } else {
                        keys[size] = key;
                        vals[size] = value;
                        size++;
                    }
                }
                return new Object2ObjectArrayMap<>(keys, vals, size);
            }
            Map<String, Object> map = new Object2ObjectOpenHashMap<>(arity);
            while (arity-- > 0) {
                String key = unpackMapKey(deduplicateStrings, depth);
                Object value = unpackValue(deduplicateStrings, lazyChildren, depth + 1);
                map.put(key, value);
            }
            return map;
        }

        private void expectNilTail(boolean deduplicateStrings, int depth) {
            Object tail = unpack0(deduplicateStrings, false, depth);
            if (!Objects.equals(tail, List.of())) {
                throw new IllegalArgumentException("Unexpected tail " + tail);
            }
        }

        private List<Object> finishList(
                List<Object> list, int remaining, boolean deduplicateStrings, boolean lazyChildren, int depth) {
            while (remaining-- > 0) {
                list.add(unpackValue(deduplicateStrings, lazyChildren, depth + 1));
            }
            expectNilTail(deduplicateStrings, depth + 1);
            return list;
        }

        private List<Object> unpackBigintList(int length, boolean deduplicateStrings, boolean lazyChildren, int depth) {
            long[] longs = new long[length];
            int count = 0;
            while (count < length && pos < end && b[pos] == SMALL_BIGINT) {
                pos++;
                longs[count++] = unpackSmallBigint();
            }
            if (count == length) {
                expectNilTail(deduplicateStrings, depth + 1);
                return new CompactLongList(longs, length);
            }
            List<Object> list = new ObjectArrayList<>(length);
            for (int i = 0; i < count; i++) {
                list.add(longs[i]);
            }
            return finishList(list, length - count, deduplicateStrings, lazyChildren, depth);
        }

        private List<Object> unpackIntList(int length, boolean deduplicateStrings, boolean lazyChildren, int depth) {
            int[] ints = new int[length];
            int count = 0;
            while (count < length && pos < end) {
                byte nextTag = b[pos];
                if (nextTag == INT) {
                    pos++;
                    ints[count++] = readIntBE();
                } else if (nextTag == SMALL_INT) {
                    pos++;
                    ints[count++] = readUnsignedByte();
                } else {
                    break;
                }
            }
            if (count == length) {
                expectNilTail(deduplicateStrings, depth + 1);
                return new CompactIntList(ints, length);
            }
            List<Object> list = new ObjectArrayList<>(length);
            for (int i = 0; i < count; i++) {
                list.add(ints[i]);
            }
            return finishList(list, length - count, deduplicateStrings, lazyChildren, depth);
        }

        private List<Object> unpackDoubleList(int length, boolean deduplicateStrings, boolean lazyChildren, int depth) {
            double[] doubles = new double[length];
            int count = 0;
            while (count < length && pos < end && b[pos] == NEW_FLOAT) {
                pos++;
                doubles[count++] = Double.longBitsToDouble(readLongBE());
            }
            if (count == length) {
                expectNilTail(deduplicateStrings, depth + 1);
                return new CompactDoubleList(doubles, length);
            }
            List<Object> list = new ObjectArrayList<>(length);
            for (int i = 0; i < count; i++) {
                list.add(doubles[i]);
            }
            return finishList(list, length - count, deduplicateStrings, lazyChildren, depth);
        }

        List<Object> unpackList(boolean deduplicateStrings, boolean lazyChildren, int depth) {
            int length = readIntBE();
            if (length < 0 || length > (end - pos)) {
                throw new IllegalArgumentException("Invalid list length " + length);
            }
            if (length == 0) {
                expectNilTail(deduplicateStrings, depth + 1);
                return new ObjectArrayList<>(0);
            }
            if (pos < end) {
                return switch (b[pos]) {
                    case SMALL_BIGINT -> unpackBigintList(length, deduplicateStrings, lazyChildren, depth);
                    case INT, SMALL_INT -> unpackIntList(length, deduplicateStrings, lazyChildren, depth);
                    case NEW_FLOAT -> unpackDoubleList(length, deduplicateStrings, lazyChildren, depth);
                    default ->
                        finishList(new ObjectArrayList<>(length), length, deduplicateStrings, lazyChildren, depth);
                };
            }
            return finishList(new ObjectArrayList<>(length), length, deduplicateStrings, lazyChildren, depth);
        }

        private Object unpackValue(boolean deduplicateStrings, boolean lazyChildren, int depth) {
            if (lazyChildren) {
                require(1);
                byte nextTag = b[pos];
                if (nextTag == MAP) {
                    int start = pos;
                    int after = skipTerm(depth);
                    int len = after - start;
                    if (len < LAZY_SLICE_MIN_BYTES) {
                        pos = start;
                        return unpack0(deduplicateStrings, false, depth);
                    }
                    return new LazyMap(b, start, len, deduplicateStrings, LAZY_DECODER);
                }
                if (nextTag == LIST) {
                    int start = pos;
                    int after = skipTerm(depth);
                    int len = after - start;
                    if (len < LAZY_SLICE_MIN_BYTES) {
                        pos = start;
                        return unpack0(deduplicateStrings, false, depth);
                    }
                    return new LazyList(b, start, len, deduplicateStrings, LAZY_DECODER);
                }
            }
            return unpack0(deduplicateStrings, lazyChildren, depth);
        }

        private int skipTerm(int depth) {
            if (depth >= MAX_DEPTH) {
                throw new IllegalArgumentException("Max ETF nesting depth exceeded");
            }
            require(1);
            int tag = b[pos++];
            switch (tag) {
                case SMALL_INT -> requireAdvance(1);
                case INT -> requireAdvance(4);
                case NEW_FLOAT -> requireAdvance(8);
                case FLOAT -> requireAdvance(31);
                case NIL -> {}
                case SMALL_BIGINT -> {
                    int arity = readUnsignedByte();
                    requireAdvance(1 + arity);
                }
                case SMALL_ATOM_UTF8, SMALL_ATOM -> {
                    int len = readUnsignedByte();
                    requireAdvance(len);
                }
                case ATOM_UTF8, ATOM, STRING -> {
                    int len = readUnsignedShort();
                    requireAdvance(len);
                }
                case BINARY -> {
                    int len = readIntBE();
                    if (len < 0) {
                        throw new IllegalArgumentException("Negative binary length " + len);
                    }
                    requireAdvance(len);
                }
                case LIST -> {
                    int len = readIntBE();
                    if (len < 0) {
                        throw new IllegalArgumentException("Negative list length " + len);
                    }
                    while (len-- > 0) {
                        skipTerm(depth + 1);
                    }
                    require(1);
                    if (b[pos++] != NIL) {
                        throw new IllegalArgumentException("Unexpected tail " + (b[pos - 1] & 0xFF));
                    }
                }
                case MAP -> {
                    int arity = readIntBE();
                    if (arity < 0) {
                        throw new IllegalArgumentException("Negative map arity " + arity);
                    }
                    while (arity-- > 0) {
                        skipTerm(depth + 1);
                        skipTerm(depth + 1);
                    }
                }
                case COMPRESSED -> skipCompressed();
                default -> throw new IllegalArgumentException("Unknown tag " + tag);
            }
            return pos;
        }

        private void skipCompressed() {
            int size = readIntBE();
            if (size < 0 || size > MAX_DIRECT_INFLATE_SIZE) {
                throw new IllegalArgumentException(
                        "Compressed ETF payload uncompressed size exceeds limit: " + Integer.toUnsignedString(size));
            }
            boolean virtual = Thread.currentThread().isVirtual();
            Inflater inflater = virtual ? new Inflater() : INFLATER_CACHE.get();
            byte[] scratch = virtual ? new byte[512] : SKIP_INFLATE_SCRATCH.get();
            try {
                inflater.setInput(b, pos, end - pos);
                int written = 0;
                while (written < size && !inflater.finished()) {
                    int maxCount = Math.min(scratch.length, size - written);
                    int count = inflater.inflate(scratch, 0, maxCount);
                    if (count == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                        break;
                    }
                    written += count;
                }
                if (written != size) {
                    throw new IllegalArgumentException(
                            "Truncated compressed ETF payload: expected " + size + ", got " + written);
                }
                pos += Math.toIntExact(inflater.getBytesRead());
            } catch (DataFormatException e) {
                throw new UncheckedIOException(new IOException(e));
            } finally {
                if (virtual) {
                    inflater.end();
                } else {
                    inflater.reset();
                }
            }
        }

        private void requireAdvance(int len) {
            if (len < 0 || pos + len > end) {
                throw new IllegalArgumentException("Unexpected end of ETF payload");
            }
            pos += len;
        }

        private long unpackSmallBigint() {
            int arity = readUnsignedByte();
            int sign = readUnsignedByte();
            require(arity);
            if (arity == 8) {
                long sum = ((long) (b[pos] & 0xFF))
                        | ((long) (b[pos + 1] & 0xFF) << 8)
                        | ((long) (b[pos + 2] & 0xFF) << 16)
                        | ((long) (b[pos + 3] & 0xFF) << 24)
                        | ((long) (b[pos + 4] & 0xFF) << 32)
                        | ((long) (b[pos + 5] & 0xFF) << 40)
                        | ((long) (b[pos + 6] & 0xFF) << 48)
                        | ((long) (b[pos + 7] & 0xFF) << 56);
                pos += 8;
                return sign == 0 ? sum : -sum;
            }
            if (arity == 4) {
                long sum = ((long) (b[pos] & 0xFF))
                        | ((long) (b[pos + 1] & 0xFF) << 8)
                        | ((long) (b[pos + 2] & 0xFF) << 16)
                        | ((long) (b[pos + 3] & 0xFF) << 24);
                pos += 4;
                return sign == 0 ? sum : -sum;
            }
            long sum = 0;
            long offset = 0;
            while (arity-- > 0) {
                sum += ((long) (b[pos++] & 0xFF)) << offset;
                offset += 8;
            }
            return sign == 0 ? sum : -sum;
        }

        private double unpackOldFloat() {
            require(31);
            String str = new String(b, pos, 31, StandardCharsets.ISO_8859_1);
            pos += 31;
            return Double.parseDouble(str);
        }

        private List<Object> unpackString() {
            int length = readUnsignedShort();
            require(length);
            byte[] bytes = new byte[length];
            System.arraycopy(b, pos, bytes, 0, length);
            pos += length;
            return new CompactByteList(bytes, length);
        }

        private String unpackBinary(boolean deduplicateStrings) {
            int length = readIntBE();
            if (length == 0) {
                return "";
            }
            require(length);
            String str = matchCommonBinary(b, pos, length);
            if (str == null) {
                if (deduplicateStrings && length <= BINARY_DEDUP_MAX_LEN) {
                    str = StringDeduplicator.intern(b, pos, length, StandardCharsets.UTF_8, BINARY_DEDUP_MAX_LEN);
                } else {
                    str = new String(b, pos, length, StandardCharsets.UTF_8);
                }
            }
            pos += length;
            return str;
        }

        private Object unpackAtom(Charset charset, int length, boolean deduplicateStrings) {
            require(length);
            if (length == 3 && b[pos] == 'n' && b[pos + 1] == 'i' && b[pos + 2] == 'l') {
                pos += 3;
                return null;
            } else if (length == 4 && b[pos] == 't' && b[pos + 1] == 'r' && b[pos + 2] == 'u' && b[pos + 3] == 'e') {
                pos += 4;
                return true;
            } else if (length == 5
                    && b[pos] == 'f'
                    && b[pos + 1] == 'a'
                    && b[pos + 2] == 'l'
                    && b[pos + 3] == 's'
                    && b[pos + 4] == 'e') {
                pos += 5;
                return false;
            }
            String value;
            if (length <= ATOM_CACHE_MAX_LEN) {
                value = lookupOrCacheAtom(b, pos, length, charset, deduplicateStrings);
            } else if (deduplicateStrings && length <= 128) {
                value = StringDeduplicator.intern(b, pos, length, charset, 128);
            } else {
                value = new String(b, pos, length, charset);
            }
            pos += length;
            return value;
        }
    }
}
