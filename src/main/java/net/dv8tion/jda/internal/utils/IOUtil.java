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
import io.netty.buffer.ByteBufAllocator;
import net.dv8tion.jda.api.utils.MediaType;
import net.dv8tion.jda.api.utils.NettyConfig;
import net.dv8tion.jda.internal.utils.requestbody.ByteBufRequestBody;

import java.io.*;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;

import javax.annotation.CheckReturnValue;
import javax.annotation.Nonnull;

public class IOUtil {
    private static final VarHandle INT_VIEW = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);

    public static void silentClose(AutoCloseable closeable) {
        try {
            if (closeable != null) {
                closeable.close();
            }
        } catch (Exception ignored) {
        }
    }

    public static void silentClose(Closeable closeable) {
        try {
            if (closeable != null) {
                closeable.close();
            }
        } catch (IOException ignored) {
        }
    }

    public static String addQuery(String base, Object... params) {
        if (params == null || params.length == 0) {
            return base;
        }
        StringBuilder builder = new StringBuilder(base.length() + params.length * 16);
        builder.append(base);
        int queryStart = base.indexOf('?');
        if (queryStart == -1) {
            builder.append('?');
        } else if (queryStart < base.length() - 1 && !base.endsWith("&") && !base.endsWith("?")) {
            builder.append('&');
        }

        Checks.check((params.length & 1) == 0, "Query parameters must be provided in key/value pairs");
        for (int i = 0; i < params.length; i += 2) {
            builder.append(params[i]).append('=');
            Object valObj = params[i + 1];
            if (valObj instanceof Integer n) {
                builder.append(n.intValue());
            } else if (valObj instanceof Long n) {
                builder.append(n.longValue());
            } else if (valObj instanceof Number) {
                builder.append(valObj);
            } else {
                String valStr = String.valueOf(valObj);
                if (isUnreservedAscii(valStr)) {
                    builder.append(valStr);
                } else {
                    builder.append(URLEncoder.encode(valStr, StandardCharsets.UTF_8));
                }
            }
            builder.append('&');
        }
        builder.setLength(builder.length() - 1);
        return builder.toString();
    }

    private static boolean isUnreservedAscii(String s) {
        for (int i = 0, n = s.length(); i < n; i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '-'
                    || c == '_'
                    || c == '.'
                    || c == '*';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /**
     * Provided as a simple way to fully read an InputStream into a byte[].
     *
     * <p>
     * This method will block until the InputStream has been fully read, so if you
     * provide an InputStream that is
     * non-finite, you're gonna have a bad time.
     *
     * @param stream
     *               The Stream to be read.
     *
     * @throws IOException
     *                     If the first byte cannot be read for any reason other
     *                     than the end of the file,
     *                     if the input stream has been closed, or if some other I/O
     *                     error occurs.
     *
     * @return A byte[] containing all of the data provided by the InputStream
     */
    public static byte[] readFully(InputStream stream) throws IOException {
        Checks.notNull(stream, "InputStream");
        return stream.readAllBytes();
    }

    /**
     * Creates a new request body that transmits the provided
     * {@link InputStream}.
     * Uses {@link NettyConfig#getGlobalAllocator()} as the allocator.
     *
     * @param contentType
     *                    The {@link MediaType MediaType} of the data
     * @param stream
     *                    The {@link InputStream} to be
     *                    transmitted
     *
     * @return ByteBufRequestBody capable of transmitting the provided InputStream
     *         of data
     */
    public static ByteBufRequestBody createRequestBody(MediaType contentType, InputStream stream) {
        return createRequestBody(contentType, stream, NettyConfig.getGlobalAllocator());
    }

    /**
     * Creates a new request body that transmits the provided
     * {@link InputStream}, using the specified allocator.
     *
     * @param contentType
     *                    The {@link MediaType MediaType} of the data
     * @param stream
     *                    The {@link InputStream} to be
     *                    transmitted
     * @param allocator
     *                    The {@link ByteBufAllocator} to use for buffer allocation
     *
     * @return ByteBufRequestBody capable of transmitting the provided InputStream
     *         of data
     */
    public static ByteBufRequestBody createRequestBody(
            MediaType contentType, InputStream stream, ByteBufAllocator allocator) {
        try {
            ByteBuf buffer = readIntoByteBuf(stream, allocator);
            return new ByteBufRequestBody(buffer, contentType);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read InputStream into ByteBuf", e);
        }
    }

    @Nonnull
    @CheckReturnValue
    public static ByteBuf readIntoByteBuf(@Nonnull InputStream stream, @Nonnull ByteBufAllocator allocator)
            throws IOException {
        Checks.notNull(stream, "InputStream");
        Checks.notNull(allocator, "ByteBufAllocator");
        if (stream instanceof FileInputStream fis) {
            FileChannel channel = fis.getChannel();
            long pos = -1;
            long remainingLong = -1;
            try {
                pos = channel.position();
                remainingLong = channel.size() - pos;
            } catch (IOException ignored) {
                // Non-seekable FileInputStream (pipe/stdin/socket) falls back to buffered stream read below
            }
            if (remainingLong > 0 && remainingLong <= Integer.MAX_VALUE) {
                int length = (int) remainingLong;
                ByteBuf buf = allocator.buffer(length);
                try {
                    int left = length;
                    while (left > 0) {
                        int read = buf.writeBytes(channel, pos, left);
                        if (read <= 0) {
                            break;
                        }
                        pos += read;
                        left -= read;
                    }
                    return buf;
                } catch (Throwable t) {
                    buf.release();
                    throw t;
                } finally {
                    silentClose(stream);
                }
            }
        }
        int available = 0;
        try {
            available = stream.available();
        } catch (IOException ignored) {
        }
        int initialCapacity = available > 0 ? Math.max(256, available) : 4096;
        ByteBuf buf = allocator.buffer(initialCapacity);
        try {
            if (buf.hasArray()) {
                int minChunk = 1024;
                int n;
                while (true) {
                    buf.ensureWritable(minChunk);
                    int writerIdx = buf.writerIndex();
                    n = stream.read(buf.array(), buf.arrayOffset() + writerIdx, buf.writableBytes());
                    if (n == -1) {
                        break;
                    }
                    if (n > 0) {
                        buf.writerIndex(writerIdx + n);
                    }
                }
                return buf;
            }
            int scratchLen = available > 0 ? Math.min(4096, available) : 4096;
            byte[] scratch = new byte[scratchLen];
            int n;
            while ((n = stream.read(scratch)) != -1) {
                if (n > 0) {
                    buf.writeBytes(scratch, 0, n);
                }
            }
            return buf;
        } catch (Throwable t) {
            buf.release();
            throw t;
        } finally {
            silentClose(stream);
        }
    }

    @Nonnull
    @CheckReturnValue
    public static ByteBuf readIntoByteBuf(
            @Nonnull Path path, @Nonnull ByteBufAllocator allocator, @Nonnull OpenOption... options)
            throws IOException {
        Checks.notNull(path, "Path");
        Checks.notNull(allocator, "ByteBufAllocator");
        Checks.notNull(options, "OpenOptions");
        long size = Files.size(path);
        if (size > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("File size exceeds maximum supported ByteBuf capacity: " + size);
        }
        int length = (int) size;
        try (FileChannel channel = FileChannel.open(path, options)) {
            ByteBuf buf = allocator.buffer(length);
            try {
                long pos = 0;
                int left = length;
                while (left > 0) {
                    int read = buf.writeBytes(channel, pos, left);
                    if (read <= 0) {
                        break;
                    }
                    pos += read;
                    left -= read;
                }
                return buf;
            } catch (Throwable t) {
                buf.release();
                throw t;
            }
        }
    }

    public static void setIntBigEndian(byte[] arr, int offset, int it) {
        INT_VIEW.set(arr, offset, it);
    }

    @Nonnull
    @CheckReturnValue
    public static ByteBuffer allocateLike(@Nonnull ByteBuffer original, int length) {
        return original.isDirect() ? ByteBuffer.allocateDirect(length) : ByteBuffer.allocate(length);
    }

    @Nonnull
    @CheckReturnValue
    public static ByteBuffer replace(@Nonnull ByteBuffer destination, @Nonnull ByteBuffer source) {
        if (destination.capacity() < source.remaining()) {
            destination = allocateLike(destination, (int) (1.25 * source.remaining()));
        }

        destination.clear();
        destination.put(source);
        destination.flip();
        return destination;
    }
}
