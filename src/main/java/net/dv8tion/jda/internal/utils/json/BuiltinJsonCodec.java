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
import it.unimi.dsi.fastutil.bytes.ByteList;
import it.unimi.dsi.fastutil.doubles.DoubleList;
import it.unimi.dsi.fastutil.ints.IntList;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.objects.Object2ObjectArrayMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.dv8tion.jda.api.exceptions.ParsingException;
import net.dv8tion.jda.api.utils.data.SerializableArray;
import net.dv8tion.jda.api.utils.data.SerializableData;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Array;
import java.math.BigInteger;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.BiConsumer;

/**
 * High-throughput Java 21 RFC-8259 JSON parser and ByteBuf/String/Stream codec used by {@link BuiltinJsonEngine}.
 */
final class BuiltinJsonCodec {
    private static final int MAX_DEPTH = 1024;
    private static final int LAZY_BYTEBUF_THRESHOLD = 4096;
    private static final int LAZY_SLICE_MIN_BYTES = 192;
    private static final int SMALL_MAP_ARRAY_THRESHOLD = 6;

    private static final int KEY_CACHE_BITS = 11;
    private static final int KEY_CACHE_SIZE = 1 << KEY_CACHE_BITS;
    private static final int KEY_CACHE_MASK = KEY_CACHE_SIZE - 1;
    private static final int KEY_CACHE_MAX_LEN = 96;
    private static final int MAX_RETAINED_SCRATCH = 64 * 1024;
    private static final double MAX_EXACT_MANTISSA = 9_007_199_254_740_991.0; // 2^53 - 1

    private static final VarHandle LONG_LE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT_LE = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);

    private static final int TRUE_INT = 't' | ('r' << 8) | ('u' << 16) | ('e' << 24);
    private static final int NULL_INT = 'n' | ('u' << 8) | ('l' << 16) | ('l' << 24);
    private static final int ALSE_INT = 'a' | ('l' << 8) | ('s' << 16) | ('e' << 24);

    private static final byte[] LONG_MIN_BYTES = "-9223372036854775808".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HEX_DIGITS = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);

    private static final byte[] ESCAPE_FLAGS = new byte[128];
    private static final byte[] DIGIT_TENS = new byte[100];
    private static final byte[] DIGIT_ONES = new byte[100];
    private static final double[] POW10 = {
        1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7, 1e8, 1e9, 1e10, 1e11, 1e12, 1e13, 1e14, 1e15, 1e16, 1e17, 1e18, 1e19,
        1e20, 1e21, 1e22
    };

    static {
        for (int i = 0; i < 0x20; i++) {
            ESCAPE_FLAGS[i] = 1;
        }
        ESCAPE_FLAGS['"'] = 1;
        ESCAPE_FLAGS['\\'] = 1;

        for (int i = 0; i < 100; i++) {
            DIGIT_TENS[i] = (byte) ('0' + (i / 10));
            DIGIT_ONES[i] = (byte) ('0' + (i % 10));
        }
    }

    private static final ThreadLocal<ReadScratch> READ_SCRATCH = ThreadLocal.withInitial(ReadScratch::new);
    private static final ThreadLocal<ByteJsonWriter> WRITE_SCRATCH = ThreadLocal.withInitial(ByteJsonWriter::new);
    private static final long KEY_TAG_SHORT2 = 0x8000_0000_0000_0000L;
    private static final long KEY_TAG_LONG = 0xC000_0000_0000_0000L;
    private static final SharedKeyEntry[] SHARED_KEY_CACHE = new SharedKeyEntry[KEY_CACHE_SIZE];

    private static final class SharedKeyEntry {
        final long km;
        final long extra;
        final byte[] longBytes;
        final String value;

        SharedKeyEntry(long km, long extra, byte[] longBytes, String value) {
            this.km = km;
            this.extra = extra;
            this.longBytes = longBytes;
            this.value = value;
        }
    }

    private static String sharedLookupAscii(byte[] b, int off, int len) {
        if (len == 0) {
            return "";
        }
        if (len <= 7) {
            long w0 = packWord(b, off, len);
            long km = ((long) len << 56) | w0;
            int slot = (int) ((km * 0x9E3779B97F4A7C15L) >>> (64 - KEY_CACHE_BITS)) & KEY_CACHE_MASK;
            SharedKeyEntry entry = SHARED_KEY_CACHE[slot];
            if (entry != null && entry.km == km) {
                return entry.value;
            }
            String value = new String(b, off, len, StandardCharsets.ISO_8859_1);
            SHARED_KEY_CACHE[slot] = new SharedKeyEntry(km, 0L, null, value);
            return value;
        }
        if (len <= 15) {
            long w0 = (long) LONG_LE.get(b, off);
            long w1 = len == 8 ? 0L : packWord(b, off + 8, len - 8);
            long km = KEY_TAG_SHORT2 | ((long) (len - 8) << 56) | w1;
            long h = (w0 * 0x9E3779B97F4A7C15L) ^ (km * 0xBF58476D1CE4E5B9L);
            int slot = (int) ((h ^ (h >>> 32)) >>> (32 - KEY_CACHE_BITS)) & KEY_CACHE_MASK;
            SharedKeyEntry entry = SHARED_KEY_CACHE[slot];
            if (entry != null && entry.km == km && entry.extra == w0) {
                return entry.value;
            }
            String value = new String(b, off, len, StandardCharsets.ISO_8859_1);
            SHARED_KEY_CACHE[slot] = new SharedKeyEntry(km, w0, null, value);
            return value;
        }
        return sharedLookupLong(b, off, len, true);
    }

    private static String sharedLookupLong(byte[] b, int off, int len, boolean ascii) {
        if (len > KEY_CACHE_MAX_LEN) {
            return new String(b, off, len, ascii ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8);
        }
        int hash = hashBytesWord(b, off, len);
        long km = KEY_TAG_LONG | (((long) len) << 32) | (hash & 0xFFFF_FFFFL);
        int slot = (hash ^ (hash >>> 16)) & KEY_CACHE_MASK;
        SharedKeyEntry entry = SHARED_KEY_CACHE[slot];
        if (entry != null
                && entry.km == km
                && entry.longBytes != null
                && entry.longBytes.length == len
                && Arrays.equals(b, off, off + len, entry.longBytes, 0, len)) {
            return entry.value;
        }
        String value = new String(b, off, len, ascii ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8);
        SHARED_KEY_CACHE[slot] = new SharedKeyEntry(km, 0L, Arrays.copyOfRange(b, off, off + len), value);
        return value;
    }

    private static String sharedLookupShort1(String s, int start, int len, long w0) {
        long km = ((long) len << 56) | w0;
        int slot = (int) ((km * 0x9E3779B97F4A7C15L) >>> (64 - KEY_CACHE_BITS)) & KEY_CACHE_MASK;
        SharedKeyEntry entry = SHARED_KEY_CACHE[slot];
        if (entry != null && entry.km == km) {
            return entry.value;
        }
        String value = s.substring(start, start + len);
        SHARED_KEY_CACHE[slot] = new SharedKeyEntry(km, 0L, null, value);
        return value;
    }

    private static String sharedLookupShort2(String s, int start, int len, long w0, long w1) {
        long km = KEY_TAG_SHORT2 | ((long) (len - 8) << 56) | w1;
        long h = (w0 * 0x9E3779B97F4A7C15L) ^ (km * 0xBF58476D1CE4E5B9L);
        int slot = (int) ((h ^ (h >>> 32)) >>> (32 - KEY_CACHE_BITS)) & KEY_CACHE_MASK;
        SharedKeyEntry entry = SHARED_KEY_CACHE[slot];
        if (entry != null && entry.km == km && entry.extra == w0) {
            return entry.value;
        }
        String value = s.substring(start, start + len);
        SHARED_KEY_CACHE[slot] = new SharedKeyEntry(km, w0, null, value);
        return value;
    }

    private static String sharedLookupAsciiLong(String s, int start, int len) {
        if (len > KEY_CACHE_MAX_LEN) {
            return s.substring(start, start + len);
        }
        byte[] keyBytes = new byte[len];
        for (int i = 0; i < len; i++) {
            keyBytes[i] = (byte) s.charAt(start + i);
        }
        int hash = hashBytesWord(keyBytes, 0, len);
        long km = KEY_TAG_LONG | (((long) len) << 32) | (hash & 0xFFFF_FFFFL);
        int slot = (hash ^ (hash >>> 16)) & KEY_CACHE_MASK;
        SharedKeyEntry entry = SHARED_KEY_CACHE[slot];
        if (entry != null
                && entry.km == km
                && entry.longBytes != null
                && entry.longBytes.length == len
                && Arrays.equals(keyBytes, entry.longBytes)) {
            return entry.value;
        }
        String value = s.substring(start, start + len);
        SHARED_KEY_CACHE[slot] = new SharedKeyEntry(km, 0L, keyBytes, value);
        return value;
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

    private static int hashBytesWord(byte[] b, int off, int len) {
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

    static final LazySliceDecoder LAZY_DECODER = new LazySliceDecoder() {
        @Override
        public boolean isRawJson() {
            return true;
        }

        @Override
        public Map<String, Object> decodeObject(
                byte[] utf8, String str, int offset, int length, boolean deduplicateStrings) {
            try {
                if (utf8 != null) {
                    ByteArrayParser parser =
                            new ByteArrayParser(utf8, offset, offset + length, deduplicateStrings, true);
                    return parser.parseObject(0);
                }
                StringParser parser = new StringParser(str, offset, offset + length, deduplicateStrings, true);
                return parser.parseObject(0);
            } catch (SyntaxException ex) {
                throw new ParsingException(ex.getMessage(), ex);
            }
        }

        @Override
        public List<Object> decodeArray(byte[] utf8, String str, int offset, int length, boolean deduplicateStrings) {
            try {
                if (utf8 != null) {
                    ByteArrayParser parser =
                            new ByteArrayParser(utf8, offset, offset + length, deduplicateStrings, true);
                    return parser.parseArray(0);
                }
                StringParser parser = new StringParser(str, offset, offset + length, deduplicateStrings, true);
                return parser.parseArray(0);
            } catch (SyntaxException ex) {
                throw new ParsingException(ex.getMessage(), ex);
            }
        }
    };

    static final class UnsupportedTypeException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        UnsupportedTypeException() {
            super(null, null, false, false);
        }
    }

    static final class SyntaxException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        SyntaxException(String msg) {
            super(msg);
        }
    }

    private BuiltinJsonCodec() {}

    static Map<String, Object> parseMap(String json) {
        return parseMap(json, false, false);
    }

    static Map<String, Object> parseMap(String json, boolean deduplicateStrings, boolean lazy) {
        StringParser parser = new StringParser(json, 0, json.length(), deduplicateStrings, lazy);
        Map<String, Object> map = parser.parseObject(0);
        parser.expectEof();
        return map;
    }

    static List<Object> parseList(String json) {
        return parseList(json, false, false);
    }

    static List<Object> parseList(String json, boolean deduplicateStrings, boolean lazy) {
        StringParser parser = new StringParser(json, 0, json.length(), deduplicateStrings, lazy);
        List<Object> list = parser.parseArray(0);
        parser.expectEof();
        return list;
    }

    static Map<String, Object> parseMap(byte[] bytes, int off, int len) {
        return parseMap(bytes, off, len, false, false);
    }

    static Map<String, Object> parseMap(byte[] bytes, int off, int len, boolean deduplicateStrings, boolean lazy) {
        ByteArrayParser parser = new ByteArrayParser(bytes, off, off + len, deduplicateStrings, lazy);
        Map<String, Object> map = parser.parseObject(0);
        parser.expectEof();
        return map;
    }

    static List<Object> parseList(byte[] bytes, int off, int len) {
        return parseList(bytes, off, len, false, false);
    }

    static List<Object> parseList(byte[] bytes, int off, int len, boolean deduplicateStrings, boolean lazy) {
        ByteArrayParser parser = new ByteArrayParser(bytes, off, off + len, deduplicateStrings, lazy);
        List<Object> list = parser.parseArray(0);
        parser.expectEof();
        return list;
    }

    static Map<String, Object> parseMap(ByteBuf buf) {
        return parseMap(buf, false, false);
    }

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

    static Map<String, Object> parseMap(ByteBuf buf, boolean deduplicateStrings, boolean lazy) {
        int readable = buf.readableBytes();
        int start = buf.readerIndex();
        int end = buf.writerIndex();
        if (lazy && readable >= LAZY_BYTEBUF_THRESHOLD) {
            byte[] owned = new byte[readable];
            buf.getBytes(start, owned);
            ByteArrayParser parser = new ByteArrayParser(owned, 0, owned.length, deduplicateStrings, true);
            Map<String, Object> result = parser.parseObject(0);
            parser.expectEof();
            buf.readerIndex(end);
            return result;
        }
        if (buf.hasArray()) {
            int base = buf.arrayOffset();
            ByteArrayParser parser =
                    new ByteArrayParser(buf.array(), base + start, base + end, deduplicateStrings, false);
            Map<String, Object> result = parser.parseObject(0);
            parser.expectEof();
            buf.readerIndex(end);
            return result;
        }
        try (ByteBufRead read = leaseByteBufBytes(buf, start, readable)) {
            ByteArrayParser parser = new ByteArrayParser(read.bytes, 0, readable, deduplicateStrings, false);
            Map<String, Object> result = parser.parseObject(0);
            parser.expectEof();
            buf.readerIndex(end);
            return result;
        }
    }

    static List<Object> parseList(ByteBuf buf) {
        return parseList(buf, false, false);
    }

    static List<Object> parseList(ByteBuf buf, boolean deduplicateStrings, boolean lazy) {
        int readable = buf.readableBytes();
        int start = buf.readerIndex();
        int end = buf.writerIndex();
        if (lazy && readable >= LAZY_BYTEBUF_THRESHOLD) {
            byte[] owned = new byte[readable];
            buf.getBytes(start, owned);
            ByteArrayParser parser = new ByteArrayParser(owned, 0, owned.length, deduplicateStrings, true);
            List<Object> result = parser.parseArray(0);
            parser.expectEof();
            buf.readerIndex(end);
            return result;
        }
        if (buf.hasArray()) {
            int base = buf.arrayOffset();
            ByteArrayParser parser =
                    new ByteArrayParser(buf.array(), base + start, base + end, deduplicateStrings, false);
            List<Object> result = parser.parseArray(0);
            parser.expectEof();
            buf.readerIndex(end);
            return result;
        }
        try (ByteBufRead read = leaseByteBufBytes(buf, start, readable)) {
            ByteArrayParser parser = new ByteArrayParser(read.bytes, 0, readable, deduplicateStrings, false);
            List<Object> result = parser.parseArray(0);
            parser.expectEof();
            buf.readerIndex(end);
            return result;
        }
    }

    static Map<String, Object> parseMap(InputStream in) throws IOException {
        return parseMap(in, false, true);
    }

    static Map<String, Object> parseMap(InputStream in, boolean deduplicateStrings, boolean lazy) throws IOException {
        byte[] bytes = readAll(in);
        return parseMap(bytes, 0, bytes.length, deduplicateStrings, lazy);
    }

    static List<Object> parseList(InputStream in) throws IOException {
        return parseList(in, false, true);
    }

    static List<Object> parseList(InputStream in, boolean deduplicateStrings, boolean lazy) throws IOException {
        byte[] bytes = readAll(in);
        return parseList(bytes, 0, bytes.length, deduplicateStrings, lazy);
    }

    static Map<String, Object> parseMap(Reader reader) throws IOException {
        return parseMap(readAll(reader), false, false);
    }

    static List<Object> parseList(Reader reader) throws IOException {
        return parseList(readAll(reader), false, false);
    }

    private static String readAll(Reader reader) throws IOException {
        StringBuilder sb = new StringBuilder(256);
        char[] buf = new char[4096];
        int n;
        while ((n = reader.read(buf, 0, buf.length)) != -1) {
            sb.append(buf, 0, n);
        }
        return sb.toString();
    }

    private static byte[] readAll(InputStream in) throws IOException {
        int avail = Math.max(256, Math.min(65536, in.available()));
        byte[] buf = new byte[avail];
        int len = 0;
        int n;
        while (true) {
            while (len < buf.length && (n = in.read(buf, len, buf.length - len)) != -1) {
                len += n;
            }
            if (len < buf.length) {
                return Arrays.copyOf(buf, len);
            }
            int next = in.read();
            if (next == -1) {
                return buf;
            }
            if (buf.length >= Integer.MAX_VALUE - 8) {
                throw new OutOfMemoryError("JSON stream exceeds maximum array size");
            }
            int newCap = buf.length >= (1 << 29) ? Integer.MAX_VALUE - 8 : buf.length << 1;
            buf = Arrays.copyOf(buf, newCap);
            buf[len++] = (byte) next;
        }
    }

    static byte[] toJsonBytes(Object value) {
        ByteJsonWriter w = acquireWriter();
        try {
            w.writeValue(value);
            return Arrays.copyOf(w.buf, w.pos);
        } finally {
            releaseWriter(w);
        }
    }

    static void writeValue(OutputStream out, Object value) throws IOException {
        ByteJsonWriter w = acquireWriter();
        try {
            w.writeValue(value);
            out.write(w.buf, 0, w.pos);
        } finally {
            releaseWriter(w);
        }
    }

    static void writeValue(ByteBuf target, Object value) {
        ByteJsonWriter w = acquireWriter();
        try {
            w.writeValue(value);
            target.writeBytes(w.buf, 0, w.pos);
        } finally {
            releaseWriter(w);
        }
    }

    static String toJsonString(Object value, boolean pretty) {
        if (!pretty) {
            ByteJsonWriter w = acquireWriter();
            try {
                w.writeValue(value);
                return new String(w.buf, 0, w.pos, w.asciiOnly ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8);
            } finally {
                releaseWriter(w);
            }
        }
        StringBuilder sb = new StringBuilder(256);
        writeValuePretty(sb, value, 0);
        return sb.toString();
    }

    private static ByteJsonWriter acquireWriter() {
        if (Thread.currentThread().isVirtual()) {
            return new ByteJsonWriter(false);
        }
        ByteJsonWriter w = WRITE_SCRATCH.get();
        if (w.inUse) {
            return new ByteJsonWriter(false);
        }
        w.inUse = true;
        w.pos = 0;
        w.asciiOnly = true;
        return w;
    }

    private static void releaseWriter(ByteJsonWriter w) {
        if (w.pooled) {
            if (w.buf.length > MAX_RETAINED_SCRATCH) {
                w.buf = new byte[4096];
            }
            w.inUse = false;
        }
    }

    private static final class ByteJsonWriter implements BiConsumer<Object, Object> {
        final boolean pooled;
        byte[] buf = new byte[4096];
        int pos;
        boolean asciiOnly = true;
        boolean inUse;

        ByteJsonWriter() {
            this.pooled = true;
        }

        ByteJsonWriter(boolean pooled) {
            this.pooled = pooled;
        }

        private void ensureCapacity(int extra) {
            int needed = pos + extra;
            if (needed < 0) {
                throw new OutOfMemoryError("JSON payload exceeds maximum array size");
            }
            if (needed > buf.length) {
                grow(needed);
            }
        }

        private void grow(int needed) {
            int cap = buf.length;
            int max = Integer.MAX_VALUE - 8;
            if (needed > max) {
                throw new OutOfMemoryError("JSON payload exceeds maximum array size");
            }
            int doubled = cap >= (1 << 29) ? max : cap << 1;
            int newCap = Math.max(doubled, needed);
            buf = Arrays.copyOf(buf, newCap);
        }

        private void writeByte(byte b) {
            ensureCapacity(1);
            buf[pos++] = b;
        }

        private void writeBytes(byte[] src) {
            int len = src.length;
            ensureCapacity(len);
            System.arraycopy(src, 0, buf, pos, len);
            pos += len;
        }

        private void writeBytes(byte[] src, int off, int len) {
            ensureCapacity(len);
            System.arraycopy(src, off, buf, pos, len);
            pos += len;
        }

        private void writeAscii(String s) {
            int len = s.length();
            ensureCapacity(len);
            int p = pos;
            byte[] dst = buf;
            for (int i = 0; i < len; i++) {
                dst[p++] = (byte) s.charAt(i);
            }
            pos = p;
        }

        void writeValue(Object value) {
            if (value == null) {
                ensureCapacity(4);
                INT_LE.set(buf, pos, NULL_INT);
                pos += 4;
                return;
            }
            if (value instanceof String s) {
                writeString(s);
                return;
            }
            if (value instanceof Boolean b) {
                if (b.booleanValue()) {
                    ensureCapacity(4);
                    INT_LE.set(buf, pos, TRUE_INT);
                    pos += 4;
                } else {
                    ensureCapacity(5);
                    buf[pos] = 'f';
                    INT_LE.set(buf, pos + 1, ALSE_INT);
                    pos += 5;
                }
                return;
            }
            if (value instanceof Integer i) {
                writeInt(i.intValue());
                return;
            }
            if (value instanceof Long l) {
                writeLong(l.longValue());
                return;
            }
            if (value instanceof Double d) {
                writeDoubleValue(d.doubleValue());
                return;
            }
            if (value instanceof Float f) {
                float v = f.floatValue();
                if (!Float.isFinite(v)) {
                    throw new UnsupportedTypeException();
                }
                writeAscii(Float.toString(v));
                return;
            }
            if (value instanceof Byte || value instanceof Short) {
                writeInt(((Number) value).intValue());
                return;
            }
            if (value instanceof Number n) {
                writeAscii(n.toString());
                return;
            }
            if (value instanceof SerializableData sd) {
                writeMap(sd.toData().toMap());
                return;
            }
            if (value instanceof SerializableArray sa) {
                writeCollection(sa.toDataArray().toList());
                return;
            }
            if (value instanceof LazyMap lm) {
                if (lm.isRawJsonBytes()) {
                    asciiOnly = false;
                    writeBytes(lm.rawBytes(), lm.rawOffset(), lm.rawLength());
                    return;
                }
                if (lm.isRawJsonString()) {
                    writeRawUtf8(lm.rawString(), lm.rawOffset(), lm.rawLength());
                    return;
                }
            }
            if (value instanceof LazyList ll) {
                if (ll.isRawJsonBytes()) {
                    asciiOnly = false;
                    writeBytes(ll.rawBytes(), ll.rawOffset(), ll.rawLength());
                    return;
                }
                if (ll.isRawJsonString()) {
                    writeRawUtf8(ll.rawString(), ll.rawOffset(), ll.rawLength());
                    return;
                }
            }
            if (value instanceof Map<?, ?> map) {
                writeMap(map);
                return;
            }
            if (value instanceof Collection<?> coll) {
                writeCollection(coll);
                return;
            }
            if (value instanceof Iterable<?> it) {
                writeByte((byte) '[');
                boolean first = true;
                for (Object elem : it) {
                    if (!first) {
                        writeByte((byte) ',');
                    }
                    first = false;
                    writeValue(elem);
                }
                writeByte((byte) ']');
                return;
            }
            if (value instanceof Character c) {
                writeString(String.valueOf(c.charValue()));
                return;
            }
            if (value.getClass().isArray()) {
                int len = Array.getLength(value);
                writeByte((byte) '[');
                for (int i = 0; i < len; i++) {
                    if (i > 0) {
                        writeByte((byte) ',');
                    }
                    writeValue(Array.get(value, i));
                }
                writeByte((byte) ']');
                return;
            }
            throw new UnsupportedTypeException();
        }

        @Override
        public void accept(Object rawKey, Object value) {
            if (!(rawKey instanceof String key)) {
                throw new UnsupportedTypeException();
            }
            writeKeyColon(key);
            writeValue(value);
            writeByte((byte) ',');
        }

        private void writeKeyColon(String s) {
            int len = s.length();
            ensureCapacity(len + 3);
            byte[] dst = buf;
            byte[] flags = ESCAPE_FLAGS;
            int p = pos;
            dst[p++] = '"';
            for (int i = 0; i < len; i++) {
                char c = s.charAt(i);
                if (c >= 0x80 || flags[c] != 0) {
                    pos = p;
                    writeStringSlow(s, i, len);
                    writeByte((byte) ':');
                    return;
                }
                dst[p++] = (byte) c;
            }
            dst[p++] = '"';
            dst[p++] = ':';
            pos = p;
        }

        private void writeMap(Map<?, ?> map) {
            writeByte((byte) '{');
            if (!map.isEmpty()) {
                int openPos = pos;
                map.forEach(this);
                if (pos > openPos) {
                    buf[pos - 1] = '}';
                    return;
                }
            }
            writeByte((byte) '}');
        }

        private void writeDoubleValue(double v) {
            if (!Double.isFinite(v)) {
                throw new UnsupportedTypeException();
            }
            writeAscii(Double.toString(v));
        }

        private void writeCollection(Collection<?> coll) {
            if (coll instanceof LazyList ll) {
                coll = ll.materialize();
            }
            writeByte((byte) '[');
            if (!coll.isEmpty()) {
                switch (coll) {
                    case CompactIntList cil
                    when cil.hasPrimitives() -> {
                        for (int i = 0, n = cil.size(); i < n; i++) {
                            if (i > 0) {
                                writeByte((byte) ',');
                            }
                            writeInt(cil.getPrimitive(i));
                        }
                    }
                    case CompactLongList cll
                    when cll.hasPrimitives() -> {
                        for (int i = 0, n = cll.size(); i < n; i++) {
                            if (i > 0) {
                                writeByte((byte) ',');
                            }
                            writeLong(cll.getPrimitive(i));
                        }
                    }
                    case CompactDoubleList cdl
                    when cdl.hasPrimitives() -> {
                        for (int i = 0, n = cdl.size(); i < n; i++) {
                            if (i > 0) {
                                writeByte((byte) ',');
                            }
                            writeDoubleValue(cdl.getPrimitive(i));
                        }
                    }
                    case CompactByteList cbl
                    when cbl.hasPrimitives() -> {
                        for (int i = 0, n = cbl.size(); i < n; i++) {
                            if (i > 0) {
                                writeByte((byte) ',');
                            }
                            writeInt(cbl.getPrimitive(i));
                        }
                    }
                    case IntList il -> {
                        for (int i = 0, n = il.size(); i < n; i++) {
                            if (i > 0) {
                                writeByte((byte) ',');
                            }
                            writeInt(il.getInt(i));
                        }
                    }
                    case LongList ll -> {
                        for (int i = 0, n = ll.size(); i < n; i++) {
                            if (i > 0) {
                                writeByte((byte) ',');
                            }
                            writeLong(ll.getLong(i));
                        }
                    }
                    case DoubleList dl -> {
                        for (int i = 0, n = dl.size(); i < n; i++) {
                            if (i > 0) {
                                writeByte((byte) ',');
                            }
                            writeDoubleValue(dl.getDouble(i));
                        }
                    }
                    case ByteList bl -> {
                        for (int i = 0, n = bl.size(); i < n; i++) {
                            if (i > 0) {
                                writeByte((byte) ',');
                            }
                            writeInt(bl.getByte(i));
                        }
                    }
                    case ObjectArrayList<?> oal -> {
                        Object[] elements = oal.elements();
                        for (int i = 0, n = oal.size(); i < n; i++) {
                            if (i > 0) {
                                writeByte((byte) ',');
                            }
                            writeValue(elements[i]);
                        }
                    }
                    case List<?> list
                    when list instanceof RandomAccess -> {
                        for (int i = 0, n = list.size(); i < n; i++) {
                            if (i > 0) {
                                writeByte((byte) ',');
                            }
                            writeValue(list.get(i));
                        }
                    }
                    default -> {
                        boolean first = true;
                        for (Object elem : coll) {
                            if (!first) {
                                writeByte((byte) ',');
                            }
                            first = false;
                            writeValue(elem);
                        }
                    }
                }
            }
            writeByte((byte) ']');
        }

        private void writeString(String s) {
            int len = s.length();
            ensureCapacity(len + 2);
            byte[] dst = buf;
            byte[] flags = ESCAPE_FLAGS;
            int p = pos;
            dst[p++] = '"';
            int i = 0;
            for (; i < len; i++) {
                char c = s.charAt(i);
                if (c >= 0x80 || flags[c] != 0) {
                    pos = p;
                    writeStringSlow(s, i, len);
                    return;
                }
                dst[p++] = (byte) c;
            }
            dst[p++] = '"';
            pos = p;
        }

        private void writeStringSlow(String s, int i, int len) {
            byte[] flags = ESCAPE_FLAGS;
            for (; i < len; i++) {
                char c = s.charAt(i);
                if (c < 0x80) {
                    if (flags[c] != 0) {
                        writeEscapedAscii(c);
                    } else {
                        ensureCapacity(1);
                        buf[pos++] = (byte) c;
                    }
                } else {
                    asciiOnly = false;
                    int cp = Character.codePointAt(s, i);
                    if (cp <= 0x7FF) {
                        ensureCapacity(2);
                        buf[pos++] = (byte) (0xC0 | (cp >> 6));
                        buf[pos++] = (byte) (0x80 | (cp & 0x3F));
                    } else if (cp <= 0xFFFF) {
                        if (Character.isSurrogate((char) cp)) {
                            ensureCapacity(1);
                            buf[pos++] = '?';
                        } else {
                            ensureCapacity(3);
                            buf[pos++] = (byte) (0xE0 | (cp >> 12));
                            buf[pos++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
                            buf[pos++] = (byte) (0x80 | (cp & 0x3F));
                        }
                    } else {
                        ensureCapacity(4);
                        buf[pos++] = (byte) (0xF0 | (cp >> 18));
                        buf[pos++] = (byte) (0x80 | ((cp >> 12) & 0x3F));
                        buf[pos++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
                        buf[pos++] = (byte) (0x80 | (cp & 0x3F));
                        i++;
                    }
                }
            }
            ensureCapacity(1);
            buf[pos++] = '"';
        }

        private void writeRawUtf8(String src, int offset, int length) {
            int end = offset + length;
            ensureCapacity(length);
            byte[] dst = buf;
            int p = pos;
            for (int i = offset; i < end; i++) {
                char c = src.charAt(i);
                if (c < 0x80) {
                    dst[p++] = (byte) c;
                } else {
                    pos = p;
                    asciiOnly = false;
                    int cp = Character.codePointAt(src, i);
                    if (cp <= 0x7FF) {
                        ensureCapacity(2);
                        buf[pos++] = (byte) (0xC0 | (cp >> 6));
                        buf[pos++] = (byte) (0x80 | (cp & 0x3F));
                    } else if (cp <= 0xFFFF) {
                        if (Character.isSurrogate((char) cp)) {
                            ensureCapacity(1);
                            buf[pos++] = '?';
                        } else {
                            ensureCapacity(3);
                            buf[pos++] = (byte) (0xE0 | (cp >> 12));
                            buf[pos++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
                            buf[pos++] = (byte) (0x80 | (cp & 0x3F));
                        }
                    } else {
                        ensureCapacity(4);
                        buf[pos++] = (byte) (0xF0 | (cp >> 18));
                        buf[pos++] = (byte) (0x80 | ((cp >> 12) & 0x3F));
                        buf[pos++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
                        buf[pos++] = (byte) (0x80 | (cp & 0x3F));
                        i++;
                    }
                    int remaining = end - i - 1;
                    if (remaining > 0) {
                        ensureCapacity(remaining);
                    }
                    dst = buf;
                    p = pos;
                }
            }
            pos = p;
        }

        private void writeEscapedAscii(char c) {
            ensureCapacity(6);
            byte[] dst = buf;
            dst[pos++] = '\\';
            switch (c) {
                case '"' -> dst[pos++] = '"';
                case '\\' -> dst[pos++] = '\\';
                case '\b' -> dst[pos++] = 'b';
                case '\f' -> dst[pos++] = 'f';
                case '\n' -> dst[pos++] = 'n';
                case '\r' -> dst[pos++] = 'r';
                case '\t' -> dst[pos++] = 't';
                default -> {
                    dst[pos++] = 'u';
                    dst[pos++] = '0';
                    dst[pos++] = '0';
                    dst[pos++] = HEX_DIGITS[(c >>> 4) & 0xF];
                    dst[pos++] = HEX_DIGITS[c & 0xF];
                }
            }
        }

        private void writeInt(int val) {
            if (val >= 0 && val < 10) {
                ensureCapacity(1);
                buf[pos++] = (byte) ('0' + val);
                return;
            }
            if (val == Integer.MIN_VALUE) {
                writeAscii("-2147483648");
                return;
            }
            ensureCapacity(11);
            byte[] dst = buf;
            if (val < 0) {
                dst[pos++] = '-';
                val = -val;
            }
            int digits = intDigits(val);
            int idx = pos + digits;
            pos = idx;
            while (val >= 100) {
                int q = val / 100;
                int r = val - q * 100;
                val = q;
                dst[--idx] = DIGIT_ONES[r];
                dst[--idx] = DIGIT_TENS[r];
            }
            if (val >= 10) {
                dst[--idx] = DIGIT_ONES[val];
                dst[--idx] = DIGIT_TENS[val];
            } else {
                dst[--idx] = (byte) ('0' + val);
            }
        }

        private void writeLong(long val) {
            if (val >= Integer.MIN_VALUE && val <= Integer.MAX_VALUE) {
                writeInt((int) val);
                return;
            }
            if (val == Long.MIN_VALUE) {
                writeBytes(LONG_MIN_BYTES);
                return;
            }
            ensureCapacity(20);
            byte[] dst = buf;
            if (val < 0L) {
                dst[pos++] = '-';
                val = -val;
            }
            int digits = longDigits(val);
            int idx = pos + digits;
            pos = idx;
            while (val > Integer.MAX_VALUE) {
                long q = val / 100L;
                int r = (int) (val - q * 100L);
                val = q;
                dst[--idx] = DIGIT_ONES[r];
                dst[--idx] = DIGIT_TENS[r];
            }
            int ival = (int) val;
            while (ival >= 100) {
                int q = ival / 100;
                int r = ival - q * 100;
                ival = q;
                dst[--idx] = DIGIT_ONES[r];
                dst[--idx] = DIGIT_TENS[r];
            }
            if (ival >= 10) {
                dst[--idx] = DIGIT_ONES[ival];
                dst[--idx] = DIGIT_TENS[ival];
            } else {
                dst[--idx] = (byte) ('0' + ival);
            }
        }
    }

    private static int intDigits(int v) {
        int p = 10;
        for (int i = 1; i < 10; i++) {
            if (v < p) {
                return i;
            }
            p *= 10;
        }
        return 10;
    }

    private static int longDigits(long v) {
        long p = 10L;
        for (int i = 1; i < 19; i++) {
            if (v < p) {
                return i;
            }
            p *= 10L;
        }
        return 19;
    }

    private static void writeValuePretty(StringBuilder sb, Object value, int depth) {
        if (value == null) {
            sb.append("null");
            return;
        }
        if (value instanceof String s) {
            writePrettyString(sb, s);
            return;
        }
        if (value instanceof Boolean b) {
            sb.append(b ? "true" : "false");
            return;
        }
        if (value instanceof Integer i) {
            sb.append(i.intValue());
            return;
        }
        if (value instanceof Long l) {
            sb.append(l.longValue());
            return;
        }
        if (value instanceof Double d) {
            double v = d.doubleValue();
            if (!Double.isFinite(v)) {
                throw new UnsupportedTypeException();
            }
            sb.append(v);
            return;
        }
        if (value instanceof Float f) {
            float v = f.floatValue();
            if (!Float.isFinite(v)) {
                throw new UnsupportedTypeException();
            }
            sb.append(v);
            return;
        }
        if (value instanceof Byte || value instanceof Short) {
            sb.append(((Number) value).intValue());
            return;
        }
        if (value instanceof Number n) {
            sb.append(n);
            return;
        }
        if (value instanceof SerializableData sd) {
            writePrettyMap(sb, sd.toData().toMap(), depth);
            return;
        }
        if (value instanceof SerializableArray sa) {
            writePrettyCollection(sb, sa.toDataArray().toList(), depth);
            return;
        }
        if (value instanceof Map<?, ?> map) {
            writePrettyMap(sb, map, depth);
            return;
        }
        if (value instanceof Collection<?> coll) {
            writePrettyCollection(sb, coll, depth);
            return;
        }
        if (value instanceof Iterable<?> it) {
            Iterator<?> iter = it.iterator();
            if (!iter.hasNext()) {
                sb.append("[ ]");
                return;
            }
            sb.append("[ ");
            boolean first = true;
            while (iter.hasNext()) {
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                writeValuePretty(sb, iter.next(), depth);
            }
            sb.append(" ]");
            return;
        }
        if (value instanceof Character c) {
            writePrettyString(sb, String.valueOf(c.charValue()));
            return;
        }
        if (value.getClass().isArray()) {
            int len = Array.getLength(value);
            if (len == 0) {
                sb.append("[ ]");
                return;
            }
            sb.append("[ ");
            for (int i = 0; i < len; i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                writeValuePretty(sb, Array.get(value, i), depth);
            }
            sb.append(" ]");
            return;
        }
        throw new UnsupportedTypeException();
    }

    private static void writePrettyMap(StringBuilder sb, Map<?, ?> map, int depth) {
        int size = map.size();
        if (size == 0) {
            sb.append("{ }");
            return;
        }
        sb.append('{');
        if (size == 1) {
            Map.Entry<?, ?> entry = map.entrySet().iterator().next();
            Object rawKey = entry.getKey();
            if (!(rawKey instanceof String key)) {
                throw new UnsupportedTypeException();
            }
            appendNewlineIndent(sb, depth + 1);
            writePrettyString(sb, key);
            sb.append(" : ");
            writeValuePretty(sb, entry.getValue(), depth + 1);
            appendNewlineIndent(sb, depth);
            sb.append('}');
            return;
        }
        if (size <= 24) {
            String[] keys = new String[size];
            Object[] vals = new Object[size];
            int idx = 0;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                Object rawKey = entry.getKey();
                if (!(rawKey instanceof String key)) {
                    throw new UnsupportedTypeException();
                }
                keys[idx] = key;
                vals[idx] = entry.getValue();
                idx++;
            }
            for (int i = 1; i < idx; i++) {
                String k = keys[i];
                Object v = vals[i];
                int j = i - 1;
                while (j >= 0 && keys[j].compareTo(k) > 0) {
                    keys[j + 1] = keys[j];
                    vals[j + 1] = vals[j];
                    j--;
                }
                keys[j + 1] = k;
                vals[j + 1] = v;
            }
            for (int i = 0; i < idx; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                appendNewlineIndent(sb, depth + 1);
                writePrettyString(sb, keys[i]);
                sb.append(" : ");
                writeValuePretty(sb, vals[i], depth + 1);
            }
            appendNewlineIndent(sb, depth);
            sb.append('}');
            return;
        }
        TreeMap<String, Object> sorted = new TreeMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            Object rawKey = entry.getKey();
            if (!(rawKey instanceof String key)) {
                throw new UnsupportedTypeException();
            }
            sorted.put(key, entry.getValue());
        }
        boolean first = true;
        for (Map.Entry<String, Object> entry : sorted.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            appendNewlineIndent(sb, depth + 1);
            writePrettyString(sb, entry.getKey());
            sb.append(" : ");
            writeValuePretty(sb, entry.getValue(), depth + 1);
        }
        appendNewlineIndent(sb, depth);
        sb.append('}');
    }

    private static void writePrettyCollection(StringBuilder sb, Collection<?> coll, int depth) {
        if (coll.isEmpty()) {
            sb.append("[ ]");
            return;
        }
        sb.append("[ ");
        if (coll instanceof RandomAccess && coll instanceof List<?> list) {
            for (int i = 0, n = list.size(); i < n; i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                writeValuePretty(sb, list.get(i), depth);
            }
        } else {
            boolean first = true;
            for (Object elem : coll) {
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                writeValuePretty(sb, elem, depth);
            }
        }
        sb.append(" ]");
    }

    private static void appendNewlineIndent(StringBuilder sb, int depth) {
        sb.append('\n');
        for (int i = 0; i < depth; i++) {
            sb.append("  ");
        }
    }

    private static void writePrettyString(StringBuilder sb, String s) {
        int len = s.length();
        sb.append('"');
        int cleanFrom = 0;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == '"' || c == '\\') {
                if (i > cleanFrom) {
                    sb.append(s, cleanFrom, i);
                }
                sb.append('\\');
                switch (c) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '\b' -> sb.append('b');
                    case '\f' -> sb.append('f');
                    case '\n' -> sb.append('n');
                    case '\r' -> sb.append('r');
                    case '\t' -> sb.append('t');
                    default -> {
                        sb.append("u00");
                        sb.append((char) HEX_DIGITS[(c >>> 4) & 0xF]);
                        sb.append((char) HEX_DIGITS[c & 0xF]);
                    }
                }
                cleanFrom = i + 1;
            }
        }
        if (cleanFrom < len) {
            sb.append(s, cleanFrom, len);
        }
        sb.append('"');
    }

    private static int hexVal(int c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return 10 + (c - 'a');
        }
        if (c >= 'A' && c <= 'F') {
            return 10 + (c - 'A');
        }
        throw new SyntaxException("Invalid hex digit");
    }

    private static final class EiselLemireTable {
        static final int MIN_EXP = -342;
        static final int MAX_EXP = 308;
        static final long[] HI;
        static final long[] LO;
        static final short[] EXP2;

        static {
            int n = MAX_EXP - MIN_EXP + 1;
            HI = new long[n];
            LO = new long[n];
            EXP2 = new short[n];
            BigInteger five = BigInteger.valueOf(5);
            for (int q = MIN_EXP; q <= MAX_EXP; q++) {
                int idx = q - MIN_EXP;
                if (q >= 0) {
                    BigInteger p5 = five.pow(q);
                    int bl = p5.bitLength();
                    BigInteger m = bl <= 128 ? p5.shiftLeft(128 - bl) : p5.shiftRight(bl - 128);
                    LO[idx] = m.longValue();
                    HI[idx] = m.shiftRight(64).longValue();
                    EXP2[idx] = (short) (q + bl - 128);
                } else {
                    BigInteger d5 = five.pow(-q);
                    int k = 127 + d5.bitLength();
                    BigInteger quot = BigInteger.ONE.shiftLeft(k).divide(d5);
                    if (quot.bitLength() < 128) {
                        k++;
                        quot = BigInteger.ONE.shiftLeft(k).divide(d5);
                    }
                    LO[idx] = quot.longValue();
                    HI[idx] = quot.shiftRight(64).longValue();
                    EXP2[idx] = (short) (q - k);
                }
            }
        }
    }

    private static double tryEiselLemire(long sig, int exp10, boolean negative) {
        if (sig == 0L) {
            return negative ? -0.0 : 0.0;
        }
        int idx = exp10 - EiselLemireTable.MIN_EXP;
        long hi = EiselLemireTable.HI[idx];
        long lo = EiselLemireTable.LO[idx];
        int exp2Base = EiselLemireTable.EXP2[idx];

        int lz = Long.numberOfLeadingZeros(sig);
        long w = sig << lz;
        long upper = Math.unsignedMultiplyHigh(w, hi);
        long lower = w * hi;
        long loProd = Math.unsignedMultiplyHigh(w, lo);
        long sumLo = lower + loProd;
        if (Long.compareUnsigned(sumLo, lower) < 0) {
            upper++;
        }
        if (Long.compareUnsigned(sumLo, -3L) >= 0) {
            return Double.NaN;
        }
        int upperBit = (int) (upper >>> 63);
        int shift = 10 + upperBit;
        long halfMask = 1L << (shift - 1);
        long lowMask = (1L << shift) - 1L;
        long frac = upper & lowMask;
        if (frac == halfMask) {
            return Double.NaN;
        }
        long m = upper >>> shift;
        if (frac > halfMask) {
            m++;
        }
        int ieeeExp = 1213 + upperBit + exp2Base - lz;
        if (m == (1L << 53)) {
            m >>>= 1;
            ieeeExp++;
        }
        if (ieeeExp <= 0 || ieeeExp >= 2047) {
            return Double.NaN;
        }
        long bits = (negative ? (1L << 63) : 0L) | ((long) ieeeExp << 52) | (m & 0x000F_FFFF_FFFF_FFFFL);
        return Double.longBitsToDouble(bits);
    }

    private static Number finishNumber(String numStr, boolean isFloat) {
        if (isFloat) {
            return Double.valueOf(Double.parseDouble(numStr));
        }
        return new BigInteger(numStr);
    }

    private abstract static class BaseParser {
        protected static final byte NUM_OTHER = 0;
        protected static final byte NUM_INT = 1;
        protected static final byte NUM_LONG = 2;
        protected static final byte NUM_DOUBLE = 3;

        protected StringBuilder strBuf;
        protected char[] charBuf;
        protected int lastInt;
        protected long lastLong;
        protected double lastDouble;
        protected Number lastOtherNumber;

        @SuppressWarnings("ReferenceEquality")
        protected static int indexOfKey(Object[] ks, int count, String key) {
            for (int i = 0; i < count; i++) {
                Object existing = ks[i];
                if (key == existing || key.equals(existing)) {
                    return i;
                }
            }
            return -1;
        }

        protected static Map<String, Object> promoteToHashMap(
                Object[] ks, Object[] vs, int count, String key, Object val) {
            Map<String, Object> map = new Object2ObjectOpenHashMap<>(12);
            for (int i = 0; i < count; i++) {
                map.put((String) ks[i], vs[i]);
            }
            map.put(key, val);
            return map;
        }

        protected static boolean isNumericStart(int c) {
            return c == '-' || (c >= '0' && c <= '9');
        }

        protected final Number boxLastNumber(byte kind) {
            return switch (kind) {
                case NUM_INT -> Integer.valueOf(lastInt);
                case NUM_LONG -> Long.valueOf(lastLong);
                case NUM_DOUBLE -> Double.valueOf(lastDouble);
                default -> lastOtherNumber;
            };
        }

        protected static List<Object> promoteInts(int[] ints, int count) {
            List<Object> list = new ObjectArrayList<>(Math.max(count + 4, 8));
            for (int i = 0; i < count; i++) {
                list.add(ints[i]);
            }
            return list;
        }

        protected static List<Object> promoteLongs(long[] longs, int count) {
            List<Object> list = new ObjectArrayList<>(Math.max(count + 4, 8));
            for (int i = 0; i < count; i++) {
                list.add(longs[i]);
            }
            return list;
        }

        protected static List<Object> promoteDoubles(double[] doubles, int count) {
            List<Object> list = new ObjectArrayList<>(Math.max(count + 4, 8));
            for (int i = 0; i < count; i++) {
                list.add(doubles[i]);
            }
            return list;
        }

        protected abstract int nextArrayToken();

        protected abstract void consumeArrayChar();

        protected abstract char readArraySeparator();

        protected abstract byte parseNumberPrimitive();

        protected abstract Object parseElement(int depth, boolean now);

        protected final List<Object> parseArrayBody(int depth, boolean now) {
            int c = nextArrayToken();
            if (c == ']') {
                consumeArrayChar();
                return new ObjectArrayList<>(0);
            }
            if (isNumericStart(c)) {
                return parseNumericArray(depth, now);
            }
            List<Object> list = new ObjectArrayList<>(4);
            list.add(parseElement(depth + 1, now));
            return finishMixedArray(depth, now, list);
        }

        private List<Object> finishMixedArray(int depth, boolean now, List<Object> list) {
            while (readArraySeparator() != ']') {
                list.add(parseElement(depth + 1, now));
            }
            return list;
        }

        private List<Object> parseNumericArray(int depth, boolean now) {
            return switch (parseNumberPrimitive()) {
                case NUM_INT -> readIntArray(depth, now);
                case NUM_LONG -> readLongArray(depth, now);
                case NUM_DOUBLE -> readDoubleArray(depth, now);
                default -> {
                    List<Object> list = new ObjectArrayList<>(4);
                    list.add(lastOtherNumber);
                    yield finishMixedArray(depth, now, list);
                }
            };
        }

        private List<Object> readIntArray(int depth, boolean now) {
            int[] ints = new int[4];
            ints[0] = lastInt;
            int count = 1;
            while (readArraySeparator() != ']') {
                if (isNumericStart(nextArrayToken())) {
                    byte nextKind = parseNumberPrimitive();
                    if (nextKind == NUM_INT) {
                        if (count == ints.length) {
                            ints = Arrays.copyOf(ints, ints.length + (ints.length >> 1) + 1);
                        }
                        ints[count++] = lastInt;
                        continue;
                    }
                    List<Object> list = promoteInts(ints, count);
                    list.add(boxLastNumber(nextKind));
                    return finishMixedArray(depth, now, list);
                }
                List<Object> list = promoteInts(ints, count);
                list.add(parseElement(depth + 1, now));
                return finishMixedArray(depth, now, list);
            }
            return new CompactIntList(ints, count);
        }

        private List<Object> readLongArray(int depth, boolean now) {
            long[] longs = new long[4];
            longs[0] = lastLong;
            int count = 1;
            while (readArraySeparator() != ']') {
                if (isNumericStart(nextArrayToken())) {
                    byte nextKind = parseNumberPrimitive();
                    if (nextKind == NUM_LONG) {
                        if (count == longs.length) {
                            longs = Arrays.copyOf(longs, longs.length + (longs.length >> 1) + 1);
                        }
                        longs[count++] = lastLong;
                        continue;
                    }
                    List<Object> list = promoteLongs(longs, count);
                    list.add(boxLastNumber(nextKind));
                    return finishMixedArray(depth, now, list);
                }
                List<Object> list = promoteLongs(longs, count);
                list.add(parseElement(depth + 1, now));
                return finishMixedArray(depth, now, list);
            }
            return new CompactLongList(longs, count);
        }

        private List<Object> readDoubleArray(int depth, boolean now) {
            double[] doubles = new double[4];
            doubles[0] = lastDouble;
            int count = 1;
            while (readArraySeparator() != ']') {
                if (isNumericStart(nextArrayToken())) {
                    byte nextKind = parseNumberPrimitive();
                    if (nextKind == NUM_DOUBLE) {
                        if (count == doubles.length) {
                            doubles = Arrays.copyOf(doubles, doubles.length + (doubles.length >> 1) + 1);
                        }
                        doubles[count++] = lastDouble;
                        continue;
                    }
                    List<Object> list = promoteDoubles(doubles, count);
                    list.add(boxLastNumber(nextKind));
                    return finishMixedArray(depth, now, list);
                }
                List<Object> list = promoteDoubles(doubles, count);
                list.add(parseElement(depth + 1, now));
                return finishMixedArray(depth, now, list);
            }
            return new CompactDoubleList(doubles, count);
        }

        protected StringBuilder borrowBuf() {
            if (strBuf == null) {
                strBuf = new StringBuilder(64);
            } else {
                strBuf.setLength(0);
            }
            return strBuf;
        }

        protected char[] borrowCharBuf() {
            if (charBuf == null) {
                charBuf = new char[256];
            }
            return charBuf;
        }

        protected char[] growCharBuf(int needed) {
            int cap = charBuf.length;
            int newCap = Math.max(cap << 1, needed);
            charBuf = Arrays.copyOf(charBuf, newCap);
            return charBuf;
        }
    }

    private static final class ByteArrayParser extends BaseParser {
        private final byte[] b;
        private final int end;
        private final boolean deduplicateStrings;
        private final boolean lazy;
        private int pos;

        ByteArrayParser(byte[] b, int start, int end, boolean deduplicateStrings, boolean lazy) {
            this.b = b;
            this.pos = start;
            this.end = end;
            this.deduplicateStrings = deduplicateStrings;
            this.lazy = lazy;
        }

        private void skipWs() {
            if (pos < end && (b[pos] & 0xFF) <= ' ') {
                skipWsSlow();
            }
        }

        private void skipWsSlow() {
            while (pos < end) {
                byte c = b[pos];
                if (c != ' ' && c != '\n' && c != '\r' && c != '\t') {
                    return;
                }
                pos++;
            }
        }

        void expectEof() {
            skipWs();
            if (pos != end) {
                throw new SyntaxException("Unexpected trailing content");
            }
        }

        Map<String, Object> parseObject(int depth) {
            if (depth >= MAX_DEPTH) {
                throw new SyntaxException("Max nesting depth exceeded");
            }
            skipWs();
            if (pos >= end || b[pos++] != '{') {
                throw new SyntaxException("Expected '{'");
            }
            skipWs();
            if (pos < end && b[pos] == '}') {
                pos++;
                return new Object2ObjectArrayMap<>();
            }
            return parseObjectBody(depth, false);
        }

        private Map<String, Object> parseObjectBody(int depth, boolean now) {
            Object[] ks = new Object[4];
            Object[] vs = new Object[4];
            int count = 0;
            Map<String, Object> map = null;
            while (true) {
                skipWs();
                String key = parseKey();
                skipWs();
                if (pos >= end || b[pos++] != ':') {
                    throw new SyntaxException("Expected ':'");
                }
                Object val = now ? parseValueNow(depth + 1) : parseValue(depth + 1);
                if (map == null) {
                    int existingIdx = indexOfKey(ks, count, key);
                    if (existingIdx >= 0) {
                        vs[existingIdx] = val;
                    } else if (count < SMALL_MAP_ARRAY_THRESHOLD) {
                        if (count == ks.length) {
                            ks = Arrays.copyOf(ks, SMALL_MAP_ARRAY_THRESHOLD);
                            vs = Arrays.copyOf(vs, SMALL_MAP_ARRAY_THRESHOLD);
                        }
                        ks[count] = key;
                        vs[count++] = val;
                    } else {
                        map = promoteToHashMap(ks, vs, count, key, val);
                    }
                } else {
                    map.put(key, val);
                }
                skipWs();
                if (pos >= end) {
                    throw new SyntaxException("Unexpected EOF in object");
                }
                byte sep = b[pos++];
                if (sep == '}') {
                    return map != null ? map : new Object2ObjectArrayMap<>(ks, vs, count);
                }
                if (sep != ',') {
                    throw new SyntaxException("Expected ',' or '}'");
                }
            }
        }

        List<Object> parseArray(int depth) {
            if (depth >= MAX_DEPTH) {
                throw new SyntaxException("Max nesting depth exceeded");
            }
            skipWs();
            if (pos >= end || b[pos++] != '[') {
                throw new SyntaxException("Expected '['");
            }
            return parseArrayBody(depth, false);
        }

        private List<Object> parseArrayNow(int depth) {
            if (depth >= MAX_DEPTH) {
                throw new SyntaxException("Max nesting depth exceeded");
            }
            pos++; // '['
            return parseArrayBody(depth, true);
        }

        @Override
        protected int nextArrayToken() {
            skipWs();
            return pos < end ? (b[pos] & 0xFF) : -1;
        }

        @Override
        protected void consumeArrayChar() {
            pos++;
        }

        @Override
        protected char readArraySeparator() {
            skipWs();
            if (pos >= end) {
                throw new SyntaxException("Unexpected EOF in array");
            }
            byte sep = b[pos++];
            if (sep != ']' && sep != ',') {
                throw new SyntaxException("Expected ',' or ']'");
            }
            return (char) sep;
        }

        @Override
        protected Object parseElement(int depth, boolean now) {
            return now ? parseValueNow(depth) : parseValue(depth);
        }

        private Object parseValue(int depth) {
            skipWs();
            if (pos >= end) {
                throw new SyntaxException("Unexpected EOF");
            }
            int c = b[pos] & 0xFF;
            if (lazy && end - pos >= LAZY_SLICE_MIN_BYTES && c == '{') {
                int start = pos;
                skipObject(depth);
                int len = pos - start;
                if (len < LAZY_SLICE_MIN_BYTES) {
                    pos = start;
                    return parseObjectNow(depth);
                }
                return new LazyMap(b, start, len, deduplicateStrings, LAZY_DECODER);
            }
            if (lazy && end - pos >= LAZY_SLICE_MIN_BYTES && c == '[') {
                int start = pos;
                skipArray(depth);
                int len = pos - start;
                if (len < LAZY_SLICE_MIN_BYTES) {
                    pos = start;
                    return parseArrayNow(depth);
                }
                return new LazyList(b, start, len, deduplicateStrings, LAZY_DECODER);
            }
            return switch (c) {
                case '"' -> parseString();
                case '{' -> parseObject(depth);
                case '[' -> parseArray(depth);
                case 't' -> parseTrue();
                case 'f' -> parseFalse();
                case 'n' -> parseNull();
                default -> parseNumber();
            };
        }

        private Map<String, Object> parseObjectNow(int depth) {
            if (depth >= MAX_DEPTH) {
                throw new SyntaxException("Max nesting depth exceeded");
            }
            pos++; // '{'
            skipWs();
            if (pos < end && b[pos] == '}') {
                pos++;
                return new Object2ObjectArrayMap<>();
            }
            return parseObjectBody(depth, true);
        }

        private Object parseValueNow(int depth) {
            skipWs();
            if (pos >= end) {
                throw new SyntaxException("Unexpected EOF");
            }
            int c = b[pos] & 0xFF;
            return switch (c) {
                case '"' -> parseString();
                case '{' -> parseObjectNow(depth);
                case '[' -> parseArrayNow(depth);
                case 't' -> parseTrue();
                case 'f' -> parseFalse();
                case 'n' -> parseNull();
                default -> parseNumber();
            };
        }

        private void skipObject(int depth) {
            if (depth >= MAX_DEPTH) {
                throw new SyntaxException("Max nesting depth exceeded");
            }
            pos++; // '{'
            skipWs();
            if (pos < end && b[pos] == '}') {
                pos++;
                return;
            }
            while (true) {
                skipWs();
                skipString();
                skipWs();
                if (pos >= end || b[pos++] != ':') {
                    throw new SyntaxException("Expected ':'");
                }
                skipValue(depth + 1);
                skipWs();
                if (pos >= end) {
                    throw new SyntaxException("Unexpected EOF in object");
                }
                byte sep = b[pos++];
                if (sep == '}') {
                    return;
                }
                if (sep != ',') {
                    throw new SyntaxException("Expected ',' or '}'");
                }
            }
        }

        private void skipArray(int depth) {
            if (depth >= MAX_DEPTH) {
                throw new SyntaxException("Max nesting depth exceeded");
            }
            pos++; // '['
            skipWs();
            if (pos < end && b[pos] == ']') {
                pos++;
                return;
            }
            while (true) {
                skipValue(depth + 1);
                skipWs();
                if (pos >= end) {
                    throw new SyntaxException("Unexpected EOF in array");
                }
                byte sep = b[pos++];
                if (sep == ']') {
                    return;
                }
                if (sep != ',') {
                    throw new SyntaxException("Expected ',' or ']'");
                }
            }
        }

        private void skipValue(int depth) {
            skipWs();
            if (pos >= end) {
                throw new SyntaxException("Unexpected EOF");
            }
            int c = b[pos] & 0xFF;
            switch (c) {
                case '"' -> skipString();
                case '{' -> skipObject(depth);
                case '[' -> skipArray(depth);
                case 't' -> skipLiteralTrue();
                case 'f' -> skipLiteralFalse();
                case 'n' -> skipLiteralNull();
                default -> skipNumber();
            }
        }

        private void skipLiteralTrue() {
            if (pos + 4 <= end && (int) INT_LE.get(b, pos) == TRUE_INT) {
                pos += 4;
                return;
            }
            throw new SyntaxException("Invalid literal");
        }

        private void skipLiteralFalse() {
            if (pos + 5 <= end && b[pos] == 'f' && (int) INT_LE.get(b, pos + 1) == ALSE_INT) {
                pos += 5;
                return;
            }
            throw new SyntaxException("Invalid literal");
        }

        private void skipLiteralNull() {
            if (pos + 4 <= end && (int) INT_LE.get(b, pos) == NULL_INT) {
                pos += 4;
                return;
            }
            throw new SyntaxException("Invalid literal");
        }

        private void skipString() {
            if (pos >= end || b[pos++] != '"') {
                throw new SyntaxException("Expected '\"'");
            }
            int p = pos;
            while (p + 8 <= end) {
                long w = (long) LONG_LE.get(b, p);
                long ctrl = (w - 0x2020202020202020L) & ~w & 0x8080808080808080L;
                long q = w ^ 0x2222222222222222L;
                long qMask = (q - 0x0101010101010101L) & ~q & 0x8080808080808080L;
                long bs = w ^ 0x5C5C5C5C5C5C5C5CL;
                long bsMask = (bs - 0x0101010101010101L) & ~bs & 0x8080808080808080L;
                long hit = ctrl | qMask | bsMask;
                if (hit != 0L) {
                    p += Long.numberOfTrailingZeros(hit) >>> 3;
                    if (b[p] == '"') {
                        pos = p + 1;
                        return;
                    }
                    break;
                }
                p += 8;
            }
            pos = p;
            while (pos < end) {
                int ch = b[pos++] & 0xFF;
                if (ch == '"') {
                    return;
                }
                if (ch < 0x20) {
                    throw new SyntaxException("Unescaped control char");
                }
                if (ch == '\\') {
                    if (pos >= end) {
                        throw new SyntaxException("Unterminated escape");
                    }
                    int esc = b[pos++] & 0xFF;
                    switch (esc) {
                        case '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> {}
                        case 'u' -> {
                            if (pos + 4 > end) {
                                throw new SyntaxException("Incomplete unicode escape");
                            }
                            hexVal(b[pos] & 0xFF);
                            hexVal(b[pos + 1] & 0xFF);
                            hexVal(b[pos + 2] & 0xFF);
                            hexVal(b[pos + 3] & 0xFF);
                            pos += 4;
                        }
                        default -> throw new SyntaxException("Invalid escape");
                    }
                }
            }
            throw new SyntaxException("Unterminated string");
        }

        private void skipNumber() {
            if (b[pos] == '-') {
                pos++;
                if (pos >= end) {
                    throw new SyntaxException("Invalid number");
                }
            }
            int first = b[pos] & 0xFF;
            if (first == '0') {
                pos++;
                if (pos < end && b[pos] >= '0' && b[pos] <= '9') {
                    throw new SyntaxException("Leading zero");
                }
            } else if (first >= '1' && first <= '9') {
                while (pos < end && b[pos] >= '0' && b[pos] <= '9') {
                    pos++;
                }
            } else {
                throw new SyntaxException("Invalid number");
            }
            if (pos < end && b[pos] == '.') {
                pos++;
                int fracStart = pos;
                while (pos < end && b[pos] >= '0' && b[pos] <= '9') {
                    pos++;
                }
                if (pos == fracStart) {
                    throw new SyntaxException("Invalid fraction");
                }
            }
            if (pos < end && (b[pos] == 'e' || b[pos] == 'E')) {
                pos++;
                if (pos < end && (b[pos] == '+' || b[pos] == '-')) {
                    pos++;
                }
                int expStart = pos;
                while (pos < end && b[pos] >= '0' && b[pos] <= '9') {
                    pos++;
                }
                if (pos == expStart) {
                    throw new SyntaxException("Invalid exponent");
                }
            }
        }

        private Boolean parseTrue() {
            if (pos + 4 <= end && (int) INT_LE.get(b, pos) == TRUE_INT) {
                pos += 4;
                return Boolean.TRUE;
            }
            throw new SyntaxException("Invalid literal");
        }

        private Boolean parseFalse() {
            if (pos + 5 <= end && b[pos] == 'f' && (int) INT_LE.get(b, pos + 1) == ALSE_INT) {
                pos += 5;
                return Boolean.FALSE;
            }
            throw new SyntaxException("Invalid literal");
        }

        private Object parseNull() {
            if (pos + 4 <= end && (int) INT_LE.get(b, pos) == NULL_INT) {
                pos += 4;
                return null;
            }
            throw new SyntaxException("Invalid literal");
        }

        private String parseKey() {
            if (pos >= end || b[pos++] != '"') {
                throw new SyntaxException("Expected '\"'");
            }
            int start = pos;
            int p = pos;
            while (p + 8 <= end) {
                long w = (long) LONG_LE.get(b, p);
                long nonAscii = w & 0x8080808080808080L;
                long ctrl = (w - 0x2020202020202020L) & ~w & 0x8080808080808080L;
                long q = w ^ 0x2222222222222222L;
                long qMask = (q - 0x0101010101010101L) & ~q & 0x8080808080808080L;
                long bs = w ^ 0x5C5C5C5C5C5C5C5CL;
                long bsMask = (bs - 0x0101010101010101L) & ~bs & 0x8080808080808080L;
                long hit = nonAscii | ctrl | qMask | bsMask;
                if (hit != 0L) {
                    p += Long.numberOfTrailingZeros(hit) >>> 3;
                    if (b[p] == '"') {
                        pos = p + 1;
                        return sharedLookupAscii(b, start, p - start);
                    }
                    break;
                }
                p += 8;
            }
            pos = p;
            boolean ascii = true;
            while (pos < end) {
                byte ch = b[pos];
                if (ch == '"') {
                    int len = pos - start;
                    pos++;
                    return ascii ? sharedLookupAscii(b, start, len) : sharedLookupLong(b, start, len, false);
                }
                if (ch < 0) {
                    ascii = false;
                } else if (ch == '\\' || ch < 0x20) {
                    if (ch < 0x20) {
                        throw new SyntaxException("Unescaped control char");
                    }
                    return parseEscapedString(start, ascii);
                }
                pos++;
            }
            throw new SyntaxException("Unterminated string");
        }

        private String parseString() {
            if (pos >= end || b[pos++] != '"') {
                throw new SyntaxException("Expected '\"'");
            }
            int start = pos;
            int p = pos;
            while (p + 8 <= end) {
                long w = (long) LONG_LE.get(b, p);
                long nonAscii = w & 0x8080808080808080L;
                long ctrl = (w - 0x2020202020202020L) & ~w & 0x8080808080808080L;
                long q = w ^ 0x2222222222222222L;
                long qMask = (q - 0x0101010101010101L) & ~q & 0x8080808080808080L;
                long bs = w ^ 0x5C5C5C5C5C5C5C5CL;
                long bsMask = (bs - 0x0101010101010101L) & ~bs & 0x8080808080808080L;
                long hit = nonAscii | ctrl | qMask | bsMask;
                if (hit != 0L) {
                    p += Long.numberOfTrailingZeros(hit) >>> 3;
                    if (b[p] == '"') {
                        pos = p + 1;
                        int len = p - start;
                        if (len == 0) {
                            return "";
                        }
                        return deduplicateStrings
                                ? StringDeduplicator.internAscii(b, start, len)
                                : new String(b, start, len, StandardCharsets.ISO_8859_1);
                    }
                    break;
                }
                p += 8;
            }
            pos = p;
            boolean ascii = true;
            while (pos < end) {
                byte ch = b[pos];
                if (ch == '"') {
                    int len = pos - start;
                    pos++;
                    if (len == 0) {
                        return "";
                    }
                    if (deduplicateStrings) {
                        return ascii
                                ? StringDeduplicator.internAscii(b, start, len)
                                : StringDeduplicator.internUtf8(b, start, len);
                    }
                    return new String(b, start, len, ascii ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8);
                }
                if (ch < 0) {
                    ascii = false;
                } else if (ch == '\\' || ch < 0x20) {
                    if (ch < 0x20) {
                        throw new SyntaxException("Unescaped control char");
                    }
                    return parseEscapedString(start, ascii);
                }
                pos++;
            }
            throw new SyntaxException("Unterminated string");
        }

        private String parseEscapedString(int start, boolean ascii) {
            char[] cb = borrowCharBuf();
            int out = 0;
            if (pos > start) {
                int prefixLen = pos - start;
                if (ascii) {
                    if (prefixLen > cb.length) {
                        cb = growCharBuf(prefixLen);
                    }
                    for (int i = start; i < pos; i++) {
                        cb[out++] = (char) b[i];
                    }
                } else {
                    out = decodeUtf8ToChars(start, pos, cb, 0);
                    cb = charBuf;
                }
            }
            while (pos < end) {
                int c = b[pos++] & 0xFF;
                if (c == '"') {
                    return deduplicateStrings ? StringDeduplicator.intern(cb, out) : new String(cb, 0, out);
                }
                if (c < 0x20) {
                    throw new SyntaxException("Unescaped control char");
                }
                if (c == '\\') {
                    if (pos >= end) {
                        throw new SyntaxException("Unterminated escape");
                    }
                    int esc = b[pos++] & 0xFF;
                    if (out >= cb.length) {
                        cb = growCharBuf(out + 1);
                    }
                    switch (esc) {
                        case '"' -> cb[out++] = '"';
                        case '\\' -> cb[out++] = '\\';
                        case '/' -> cb[out++] = '/';
                        case 'b' -> cb[out++] = '\b';
                        case 'f' -> cb[out++] = '\f';
                        case 'n' -> cb[out++] = '\n';
                        case 'r' -> cb[out++] = '\r';
                        case 't' -> cb[out++] = '\t';
                        case 'u' -> {
                            if (pos + 4 > end) {
                                throw new SyntaxException("Incomplete unicode escape");
                            }
                            int code = (hexVal(b[pos] & 0xFF) << 12)
                                    | (hexVal(b[pos + 1] & 0xFF) << 8)
                                    | (hexVal(b[pos + 2] & 0xFF) << 4)
                                    | hexVal(b[pos + 3] & 0xFF);
                            pos += 4;
                            cb[out++] = (char) code;
                        }
                        default -> throw new SyntaxException("Invalid escape");
                    }
                } else if (c < 0x80) {
                    if (out >= cb.length) {
                        cb = growCharBuf(out + 1);
                    }
                    cb[out++] = (char) c;
                } else {
                    int segStart = pos - 1;
                    while (pos < end) {
                        int next = b[pos] & 0xFF;
                        if (next == '"' || next == '\\' || next < 0x20) {
                            break;
                        }
                        pos++;
                    }
                    out = decodeUtf8ToChars(segStart, pos, cb, out);
                    cb = charBuf;
                }
            }
            throw new SyntaxException("Unterminated string");
        }

        private int decodeUtf8ToChars(int from, int to, char[] cb, int out) {
            int startOut = out;
            int maxNeeded = out + (to - from);
            if (maxNeeded > cb.length) {
                cb = growCharBuf(maxNeeded);
            }
            int i = from;
            while (i < to) {
                int b0 = b[i++] & 0xFF;
                if (b0 < 0x80) {
                    cb[out++] = (char) b0;
                } else if (b0 >= 0xC2 && b0 <= 0xDF && i < to) {
                    int b1 = b[i++] & 0xFF;
                    if ((b1 & 0xC0) == 0x80) {
                        cb[out++] = (char) (((b0 & 0x1F) << 6) | (b1 & 0x3F));
                    } else {
                        String fallback = new String(b, from, to - from, StandardCharsets.UTF_8);
                        return appendFallbackString(cb, startOut, fallback);
                    }
                } else if (b0 >= 0xE0 && b0 <= 0xEF && i + 1 < to) {
                    int b1 = b[i++] & 0xFF;
                    int b2 = b[i++] & 0xFF;
                    if ((b1 & 0xC0) == 0x80
                            && (b2 & 0xC0) == 0x80
                            && !(b0 == 0xE0 && b1 < 0xA0)
                            && !(b0 == 0xED && b1 >= 0xA0)) {
                        cb[out++] = (char) (((b0 & 0x0F) << 12) | ((b1 & 0x3F) << 6) | (b2 & 0x3F));
                    } else {
                        String fallback = new String(b, from, to - from, StandardCharsets.UTF_8);
                        return appendFallbackString(cb, startOut, fallback);
                    }
                } else if (b0 >= 0xF0 && b0 <= 0xF4 && i + 2 < to) {
                    int b1 = b[i++] & 0xFF;
                    int b2 = b[i++] & 0xFF;
                    int b3 = b[i++] & 0xFF;
                    if ((b1 & 0xC0) == 0x80
                            && (b2 & 0xC0) == 0x80
                            && (b3 & 0xC0) == 0x80
                            && !(b0 == 0xF0 && b1 < 0x90)
                            && !(b0 == 0xF4 && b1 > 0x8F)) {
                        int cp = ((b0 & 0x07) << 18) | ((b1 & 0x3F) << 12) | ((b2 & 0x3F) << 6) | (b3 & 0x3F);
                        cb[out++] = Character.highSurrogate(cp);
                        cb[out++] = Character.lowSurrogate(cp);
                    } else {
                        String fallback = new String(b, from, to - from, StandardCharsets.UTF_8);
                        return appendFallbackString(cb, startOut, fallback);
                    }
                } else {
                    String fallback = new String(b, from, to - from, StandardCharsets.UTF_8);
                    return appendFallbackString(cb, startOut, fallback);
                }
            }
            return out;
        }

        private int appendFallbackString(char[] cb, int startOut, String s) {
            int len = s.length();
            if (startOut + len > cb.length) {
                cb = growCharBuf(startOut + len);
            }
            s.getChars(0, len, cb, startOut);
            return startOut + len;
        }

        private Number parseNumber() {
            return boxLastNumber(parseNumberPrimitive());
        }

        @Override
        protected byte parseNumberPrimitive() {
            int start = pos;
            boolean negative = false;
            if (b[pos] == '-') {
                negative = true;
                pos++;
                if (pos >= end) {
                    throw new SyntaxException("Invalid number");
                }
            }
            long acc = 0L;
            int sigDigits = 0;
            boolean overflow = false;
            int first = b[pos] & 0xFF;
            if (first == '0') {
                pos++;
                if (pos < end && b[pos] >= '0' && b[pos] <= '9') {
                    throw new SyntaxException("Leading zero");
                }
            } else if (first >= '1' && first <= '9') {
                while (pos < end) {
                    int d = b[pos] - '0';
                    if (d < 0 || d > 9) {
                        break;
                    }
                    if (!overflow) {
                        if (sigDigits < 18) {
                            acc = acc * 10L + d;
                            sigDigits++;
                        } else if (sigDigits == 18) {
                            if (acc < 922_337_203_685_477_580L || (acc == 922_337_203_685_477_580L && d <= 7)) {
                                acc = acc * 10L + d;
                            } else if (negative && acc == 922_337_203_685_477_580L && d == 8) {
                                acc = Long.MIN_VALUE;
                            } else {
                                overflow = true;
                            }
                            sigDigits = 19;
                        } else {
                            overflow = true;
                        }
                    }
                    pos++;
                }
            } else {
                throw new SyntaxException("Invalid number");
            }
            boolean isFloat = false;
            int fracDigits = 0;
            if (pos < end && b[pos] == '.') {
                isFloat = true;
                pos++;
                int fracStart = pos;
                while (pos < end) {
                    int d = b[pos] - '0';
                    if (d < 0 || d > 9) {
                        break;
                    }
                    fracDigits++;
                    if (!overflow) {
                        if (sigDigits < 18) {
                            acc = acc * 10L + d;
                            if (acc != 0L) {
                                sigDigits++;
                            }
                        } else {
                            overflow = true;
                        }
                    }
                    pos++;
                }
                if (pos == fracStart) {
                    throw new SyntaxException("Invalid fraction");
                }
            }
            int expVal = 0;
            boolean expOverflow = false;
            if (pos < end && (b[pos] == 'e' || b[pos] == 'E')) {
                isFloat = true;
                pos++;
                boolean expNeg = false;
                if (pos < end) {
                    byte sgn = b[pos];
                    if (sgn == '-') {
                        expNeg = true;
                        pos++;
                    } else if (sgn == '+') {
                        pos++;
                    }
                }
                int expStart = pos;
                while (pos < end) {
                    int d = b[pos] - '0';
                    if (d < 0 || d > 9) {
                        break;
                    }
                    if (!expOverflow) {
                        if (expVal > 100_000) {
                            expOverflow = true;
                        } else {
                            expVal = expVal * 10 + d;
                        }
                    }
                    pos++;
                }
                if (pos == expStart) {
                    throw new SyntaxException("Invalid exponent");
                }
                if (expNeg) {
                    expVal = -expVal;
                }
            }
            if (!isFloat) {
                if (!overflow) {
                    long val = (acc == Long.MIN_VALUE) ? Long.MIN_VALUE : (negative ? -acc : acc);
                    if (val == (int) val) {
                        lastInt = (int) val;
                        return NUM_INT;
                    }
                    lastLong = val;
                    return NUM_LONG;
                }
                lastOtherNumber = finishNumber(new String(b, start, pos - start, StandardCharsets.ISO_8859_1), false);
                return NUM_OTHER;
            }
            if (!overflow && !expOverflow) {
                if (acc == 0L) {
                    lastDouble = negative ? -0.0 : 0.0;
                    return NUM_DOUBLE;
                }
                int exp10 = expVal - fracDigits;
                if (sigDigits <= 15 && acc <= MAX_EXACT_MANTISSA && exp10 >= -22 && exp10 <= 22) {
                    double v = (double) acc;
                    if (exp10 > 0) {
                        v *= POW10[exp10];
                    } else if (exp10 < 0) {
                        v /= POW10[-exp10];
                    }
                    lastDouble = negative ? -v : v;
                    return NUM_DOUBLE;
                }
                if (sigDigits <= 18 && exp10 >= EiselLemireTable.MIN_EXP && exp10 <= EiselLemireTable.MAX_EXP) {
                    double v = tryEiselLemire(acc, exp10, negative);
                    if (!Double.isNaN(v)) {
                        lastDouble = v;
                        return NUM_DOUBLE;
                    }
                }
            }
            lastDouble = Double.parseDouble(new String(b, start, pos - start, StandardCharsets.ISO_8859_1));
            return NUM_DOUBLE;
        }
    }

    private static final class StringParser extends BaseParser {
        private final String s;
        private final int end;
        private final boolean deduplicateStrings;
        private final boolean lazy;
        private int pos;

        StringParser(String s, int start, int end, boolean deduplicateStrings, boolean lazy) {
            this.s = s;
            this.pos = start;
            this.end = end;
            this.deduplicateStrings = deduplicateStrings;
            this.lazy = lazy;
        }

        private void skipWs() {
            if (pos < end && s.charAt(pos) <= ' ') {
                skipWsSlow();
            }
        }

        private void skipWsSlow() {
            while (pos < end) {
                char c = s.charAt(pos);
                if (c != ' ' && c != '\n' && c != '\r' && c != '\t') {
                    return;
                }
                pos++;
            }
        }

        void expectEof() {
            skipWs();
            if (pos != end) {
                throw new SyntaxException("Unexpected trailing content");
            }
        }

        Map<String, Object> parseObject(int depth) {
            if (depth >= MAX_DEPTH) {
                throw new SyntaxException("Max nesting depth exceeded");
            }
            skipWs();
            if (pos >= end || s.charAt(pos++) != '{') {
                throw new SyntaxException("Expected '{'");
            }
            skipWs();
            if (pos < end && s.charAt(pos) == '}') {
                pos++;
                return new Object2ObjectArrayMap<>();
            }
            return parseObjectBody(depth, false);
        }

        private Map<String, Object> parseObjectBody(int depth, boolean now) {
            Object[] ks = new Object[4];
            Object[] vs = new Object[4];
            int count = 0;
            Map<String, Object> map = null;
            while (true) {
                skipWs();
                String key = parseKey();
                skipWs();
                if (pos >= end || s.charAt(pos++) != ':') {
                    throw new SyntaxException("Expected ':'");
                }
                Object val = now ? parseValueNow(depth + 1) : parseValue(depth + 1);
                if (map == null) {
                    int existingIdx = indexOfKey(ks, count, key);
                    if (existingIdx >= 0) {
                        vs[existingIdx] = val;
                    } else if (count < SMALL_MAP_ARRAY_THRESHOLD) {
                        if (count == ks.length) {
                            ks = Arrays.copyOf(ks, SMALL_MAP_ARRAY_THRESHOLD);
                            vs = Arrays.copyOf(vs, SMALL_MAP_ARRAY_THRESHOLD);
                        }
                        ks[count] = key;
                        vs[count++] = val;
                    } else {
                        map = promoteToHashMap(ks, vs, count, key, val);
                    }
                } else {
                    map.put(key, val);
                }
                skipWs();
                if (pos >= end) {
                    throw new SyntaxException("Unexpected EOF in object");
                }
                char sep = s.charAt(pos++);
                if (sep == '}') {
                    return map != null ? map : new Object2ObjectArrayMap<>(ks, vs, count);
                }
                if (sep != ',') {
                    throw new SyntaxException("Expected ',' or '}'");
                }
            }
        }

        List<Object> parseArray(int depth) {
            if (depth >= MAX_DEPTH) {
                throw new SyntaxException("Max nesting depth exceeded");
            }
            skipWs();
            if (pos >= end || s.charAt(pos++) != '[') {
                throw new SyntaxException("Expected '['");
            }
            return parseArrayBody(depth, false);
        }

        private List<Object> parseArrayNow(int depth) {
            if (depth >= MAX_DEPTH) {
                throw new SyntaxException("Max nesting depth exceeded");
            }
            pos++;
            return parseArrayBody(depth, true);
        }

        @Override
        protected int nextArrayToken() {
            skipWs();
            return pos < end ? s.charAt(pos) : -1;
        }

        @Override
        protected void consumeArrayChar() {
            pos++;
        }

        @Override
        protected char readArraySeparator() {
            skipWs();
            if (pos >= end) {
                throw new SyntaxException("Unexpected EOF in array");
            }
            char sep = s.charAt(pos++);
            if (sep != ']' && sep != ',') {
                throw new SyntaxException("Expected ',' or ']'");
            }
            return sep;
        }

        @Override
        protected Object parseElement(int depth, boolean now) {
            return now ? parseValueNow(depth) : parseValue(depth);
        }

        private Object parseValue(int depth) {
            skipWs();
            if (pos >= end) {
                throw new SyntaxException("Unexpected EOF");
            }
            char c = s.charAt(pos);
            if (lazy && end - pos >= LAZY_SLICE_MIN_BYTES && c == '{') {
                int start = pos;
                skipObject(depth);
                int len = pos - start;
                if (len < LAZY_SLICE_MIN_BYTES) {
                    pos = start;
                    return parseObjectNow(depth);
                }
                return new LazyMap(s, start, len, deduplicateStrings, LAZY_DECODER);
            }
            if (lazy && end - pos >= LAZY_SLICE_MIN_BYTES && c == '[') {
                int start = pos;
                skipArray(depth);
                int len = pos - start;
                if (len < LAZY_SLICE_MIN_BYTES) {
                    pos = start;
                    return parseArrayNow(depth);
                }
                return new LazyList(s, start, len, deduplicateStrings, LAZY_DECODER);
            }
            return switch (c) {
                case '"' -> parseString();
                case '{' -> parseObject(depth);
                case '[' -> parseArray(depth);
                case 't' -> parseTrue();
                case 'f' -> parseFalse();
                case 'n' -> parseNull();
                default -> parseNumber();
            };
        }

        private Map<String, Object> parseObjectNow(int depth) {
            if (depth >= MAX_DEPTH) {
                throw new SyntaxException("Max nesting depth exceeded");
            }
            pos++;
            skipWs();
            if (pos < end && s.charAt(pos) == '}') {
                pos++;
                return new Object2ObjectArrayMap<>();
            }
            return parseObjectBody(depth, true);
        }

        private Object parseValueNow(int depth) {
            skipWs();
            if (pos >= end) {
                throw new SyntaxException("Unexpected EOF");
            }
            char c = s.charAt(pos);
            return switch (c) {
                case '"' -> parseString();
                case '{' -> parseObjectNow(depth);
                case '[' -> parseArrayNow(depth);
                case 't' -> parseTrue();
                case 'f' -> parseFalse();
                case 'n' -> parseNull();
                default -> parseNumber();
            };
        }

        private void skipObject(int depth) {
            if (depth >= MAX_DEPTH) {
                throw new SyntaxException("Max nesting depth exceeded");
            }
            pos++;
            skipWs();
            if (pos < end && s.charAt(pos) == '}') {
                pos++;
                return;
            }
            while (true) {
                skipWs();
                skipString();
                skipWs();
                if (pos >= end || s.charAt(pos++) != ':') {
                    throw new SyntaxException("Expected ':'");
                }
                skipValue(depth + 1);
                skipWs();
                if (pos >= end) {
                    throw new SyntaxException("Unexpected EOF in object");
                }
                char sep = s.charAt(pos++);
                if (sep == '}') {
                    return;
                }
                if (sep != ',') {
                    throw new SyntaxException("Expected ',' or '}'");
                }
            }
        }

        private void skipArray(int depth) {
            if (depth >= MAX_DEPTH) {
                throw new SyntaxException("Max nesting depth exceeded");
            }
            pos++;
            skipWs();
            if (pos < end && s.charAt(pos) == ']') {
                pos++;
                return;
            }
            while (true) {
                skipValue(depth + 1);
                skipWs();
                if (pos >= end) {
                    throw new SyntaxException("Unexpected EOF in array");
                }
                char sep = s.charAt(pos++);
                if (sep == ']') {
                    return;
                }
                if (sep != ',') {
                    throw new SyntaxException("Expected ',' or ']'");
                }
            }
        }

        private void skipValue(int depth) {
            skipWs();
            if (pos >= end) {
                throw new SyntaxException("Unexpected EOF");
            }
            char c = s.charAt(pos);
            switch (c) {
                case '"' -> skipString();
                case '{' -> skipObject(depth);
                case '[' -> skipArray(depth);
                case 't' -> skipLiteralTrue();
                case 'f' -> skipLiteralFalse();
                case 'n' -> skipLiteralNull();
                default -> skipNumber();
            }
        }

        private void skipLiteralTrue() {
            if (pos + 4 <= end && s.charAt(pos + 1) == 'r' && s.charAt(pos + 2) == 'u' && s.charAt(pos + 3) == 'e') {
                pos += 4;
                return;
            }
            throw new SyntaxException("Invalid literal");
        }

        private void skipLiteralFalse() {
            if (pos + 5 <= end
                    && s.charAt(pos + 1) == 'a'
                    && s.charAt(pos + 2) == 'l'
                    && s.charAt(pos + 3) == 's'
                    && s.charAt(pos + 4) == 'e') {
                pos += 5;
                return;
            }
            throw new SyntaxException("Invalid literal");
        }

        private void skipLiteralNull() {
            if (pos + 4 <= end && s.charAt(pos + 1) == 'u' && s.charAt(pos + 2) == 'l' && s.charAt(pos + 3) == 'l') {
                pos += 4;
                return;
            }
            throw new SyntaxException("Invalid literal");
        }

        private void skipString() {
            if (pos >= end || s.charAt(pos++) != '"') {
                throw new SyntaxException("Expected '\"'");
            }
            while (pos < end) {
                char ch = s.charAt(pos++);
                if (ch == '"') {
                    return;
                }
                if (ch < 0x20) {
                    throw new SyntaxException("Unescaped control char");
                }
                if (ch == '\\') {
                    if (pos >= end) {
                        throw new SyntaxException("Unterminated escape");
                    }
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> {}
                        case 'u' -> {
                            if (pos + 4 > end) {
                                throw new SyntaxException("Incomplete unicode escape");
                            }
                            hexVal(s.charAt(pos));
                            hexVal(s.charAt(pos + 1));
                            hexVal(s.charAt(pos + 2));
                            hexVal(s.charAt(pos + 3));
                            pos += 4;
                        }
                        default -> throw new SyntaxException("Invalid escape");
                    }
                }
            }
            throw new SyntaxException("Unterminated string");
        }

        private void skipNumber() {
            if (s.charAt(pos) == '-') {
                pos++;
                if (pos >= end) {
                    throw new SyntaxException("Invalid number");
                }
            }
            char first = s.charAt(pos);
            if (first == '0') {
                pos++;
                if (pos < end && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    throw new SyntaxException("Leading zero");
                }
            } else if (first >= '1' && first <= '9') {
                while (pos < end && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
            } else {
                throw new SyntaxException("Invalid number");
            }
            if (pos < end && s.charAt(pos) == '.') {
                pos++;
                int fracStart = pos;
                while (pos < end && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
                if (pos == fracStart) {
                    throw new SyntaxException("Invalid fraction");
                }
            }
            if (pos < end && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                pos++;
                if (pos < end && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) {
                    pos++;
                }
                int expStart = pos;
                while (pos < end && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
                if (pos == expStart) {
                    throw new SyntaxException("Invalid exponent");
                }
            }
        }

        private Boolean parseTrue() {
            if (pos + 4 <= end && s.charAt(pos + 1) == 'r' && s.charAt(pos + 2) == 'u' && s.charAt(pos + 3) == 'e') {
                pos += 4;
                return Boolean.TRUE;
            }
            throw new SyntaxException("Invalid literal");
        }

        private Boolean parseFalse() {
            if (pos + 5 <= end
                    && s.charAt(pos + 1) == 'a'
                    && s.charAt(pos + 2) == 'l'
                    && s.charAt(pos + 3) == 's'
                    && s.charAt(pos + 4) == 'e') {
                pos += 5;
                return Boolean.FALSE;
            }
            throw new SyntaxException("Invalid literal");
        }

        private Object parseNull() {
            if (pos + 4 <= end && s.charAt(pos + 1) == 'u' && s.charAt(pos + 2) == 'l' && s.charAt(pos + 3) == 'l') {
                pos += 4;
                return null;
            }
            throw new SyntaxException("Invalid literal");
        }

        private String parseKey() {
            if (pos >= end || s.charAt(pos++) != '"') {
                throw new SyntaxException("Expected '\"'");
            }
            int start = pos;
            long w0 = 0L;
            long w1 = 0L;
            boolean nonAscii = false;
            int idx = 0;
            while (pos < end) {
                char ch = s.charAt(pos);
                if (ch == '"') {
                    pos++;
                    if (idx == 0) {
                        return "";
                    }
                    if (nonAscii) {
                        return s.substring(start, start + idx);
                    }
                    if (idx <= 7) {
                        return sharedLookupShort1(s, start, idx, w0);
                    }
                    if (idx <= 15) {
                        return sharedLookupShort2(s, start, idx, w0, w1);
                    }
                    return sharedLookupAsciiLong(s, start, idx);
                }
                if (ch == '\\' || ch < 0x20) {
                    if (ch < 0x20) {
                        throw new SyntaxException("Unescaped control char");
                    }
                    return parseEscapedString(start);
                }
                if (ch > 0x7F) {
                    nonAscii = true;
                } else if (idx < 8) {
                    w0 |= ((long) ch) << (idx << 3);
                } else if (idx < 15) {
                    w1 |= ((long) ch) << ((idx - 8) << 3);
                }
                idx++;
                pos++;
            }
            throw new SyntaxException("Unterminated string");
        }

        private String parseString() {
            if (pos >= end || s.charAt(pos++) != '"') {
                throw new SyntaxException("Expected '\"'");
            }
            int start = pos;
            while (pos < end) {
                char ch = s.charAt(pos);
                if (ch == '"') {
                    int len = pos - start;
                    pos++;
                    if (len == 0) {
                        return "";
                    }
                    return deduplicateStrings
                            ? StringDeduplicator.intern(s, start, len)
                            : s.substring(start, start + len);
                }
                if (ch == '\\' || ch < 0x20) {
                    if (ch < 0x20) {
                        throw new SyntaxException("Unescaped control char");
                    }
                    return parseEscapedString(start);
                }
                pos++;
            }
            throw new SyntaxException("Unterminated string");
        }

        private String parseEscapedString(int start) {
            StringBuilder sb = borrowBuf();
            if (pos > start) {
                sb.append(s, start, pos);
            }
            while (pos < end) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return deduplicateStrings ? StringDeduplicator.intern(sb) : sb.toString();
                }
                if (c < 0x20) {
                    throw new SyntaxException("Unescaped control char");
                }
                if (c == '\\') {
                    if (pos >= end) {
                        throw new SyntaxException("Unterminated escape");
                    }
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > end) {
                                throw new SyntaxException("Incomplete unicode escape");
                            }
                            int code = (hexVal(s.charAt(pos)) << 12)
                                    | (hexVal(s.charAt(pos + 1)) << 8)
                                    | (hexVal(s.charAt(pos + 2)) << 4)
                                    | hexVal(s.charAt(pos + 3));
                            pos += 4;
                            sb.append((char) code);
                        }
                        default -> throw new SyntaxException("Invalid escape");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new SyntaxException("Unterminated string");
        }

        private Number parseNumber() {
            return boxLastNumber(parseNumberPrimitive());
        }

        @Override
        protected byte parseNumberPrimitive() {
            int start = pos;
            boolean negative = false;
            if (s.charAt(pos) == '-') {
                negative = true;
                pos++;
                if (pos >= end) {
                    throw new SyntaxException("Invalid number");
                }
            }
            long acc = 0L;
            int sigDigits = 0;
            boolean overflow = false;
            char first = s.charAt(pos);
            if (first == '0') {
                pos++;
                if (pos < end && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    throw new SyntaxException("Leading zero");
                }
            } else if (first >= '1' && first <= '9') {
                while (pos < end) {
                    int d = s.charAt(pos) - '0';
                    if (d < 0 || d > 9) {
                        break;
                    }
                    if (!overflow) {
                        if (sigDigits < 18) {
                            acc = acc * 10L + d;
                            sigDigits++;
                        } else if (sigDigits == 18) {
                            if (acc < 922_337_203_685_477_580L || (acc == 922_337_203_685_477_580L && d <= 7)) {
                                acc = acc * 10L + d;
                            } else if (negative && acc == 922_337_203_685_477_580L && d == 8) {
                                acc = Long.MIN_VALUE;
                            } else {
                                overflow = true;
                            }
                            sigDigits = 19;
                        } else {
                            overflow = true;
                        }
                    }
                    pos++;
                }
            } else {
                throw new SyntaxException("Invalid number");
            }
            boolean isFloat = false;
            int fracDigits = 0;
            if (pos < end && s.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                int fracStart = pos;
                while (pos < end) {
                    int d = s.charAt(pos) - '0';
                    if (d < 0 || d > 9) {
                        break;
                    }
                    fracDigits++;
                    if (!overflow) {
                        if (sigDigits < 18) {
                            acc = acc * 10L + d;
                            if (acc != 0L) {
                                sigDigits++;
                            }
                        } else {
                            overflow = true;
                        }
                    }
                    pos++;
                }
                if (pos == fracStart) {
                    throw new SyntaxException("Invalid fraction");
                }
            }
            int expVal = 0;
            boolean expOverflow = false;
            if (pos < end && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                boolean expNeg = false;
                if (pos < end) {
                    char sgn = s.charAt(pos);
                    if (sgn == '-') {
                        expNeg = true;
                        pos++;
                    } else if (sgn == '+') {
                        pos++;
                    }
                }
                int expStart = pos;
                while (pos < end) {
                    int d = s.charAt(pos) - '0';
                    if (d < 0 || d > 9) {
                        break;
                    }
                    if (!expOverflow) {
                        if (expVal > 100_000) {
                            expOverflow = true;
                        } else {
                            expVal = expVal * 10 + d;
                        }
                    }
                    pos++;
                }
                if (pos == expStart) {
                    throw new SyntaxException("Invalid exponent");
                }
                if (expNeg) {
                    expVal = -expVal;
                }
            }
            if (!isFloat) {
                if (!overflow) {
                    long val = (acc == Long.MIN_VALUE) ? Long.MIN_VALUE : (negative ? -acc : acc);
                    if (val == (int) val) {
                        lastInt = (int) val;
                        return NUM_INT;
                    }
                    lastLong = val;
                    return NUM_LONG;
                }
                lastOtherNumber = finishNumber(s.substring(start, pos), false);
                return NUM_OTHER;
            }
            if (!overflow && !expOverflow) {
                if (acc == 0L) {
                    lastDouble = negative ? -0.0 : 0.0;
                    return NUM_DOUBLE;
                }
                int exp10 = expVal - fracDigits;
                if (sigDigits <= 15 && acc <= MAX_EXACT_MANTISSA && exp10 >= -22 && exp10 <= 22) {
                    double v = (double) acc;
                    if (exp10 > 0) {
                        v *= POW10[exp10];
                    } else if (exp10 < 0) {
                        v /= POW10[-exp10];
                    }
                    lastDouble = negative ? -v : v;
                    return NUM_DOUBLE;
                }
                if (sigDigits <= 18 && exp10 >= EiselLemireTable.MIN_EXP && exp10 <= EiselLemireTable.MAX_EXP) {
                    double v = tryEiselLemire(acc, exp10, negative);
                    if (!Double.isNaN(v)) {
                        lastDouble = v;
                        return NUM_DOUBLE;
                    }
                }
            }
            lastDouble = Double.parseDouble(s.substring(start, pos));
            return NUM_DOUBLE;
        }
    }
}
