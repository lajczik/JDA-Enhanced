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

package net.dv8tion.jda.internal.utils.requestbody;

import io.netty.buffer.*;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.util.IllegalReferenceCountException;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.ReferenceCounted;
import net.dv8tion.jda.api.utils.MediaType;
import net.dv8tion.jda.internal.utils.Checks;
import net.dv8tion.jda.internal.utils.IOUtil;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

public class MultipartBody extends RequestBody implements ReferenceCounted, Closeable {
    private static final VarHandle REF_CNT_HANDLE;
    private static final VarHandle CLOSED_HANDLE;
    private static final ByteBuf CRLF_BUF =
            Unpooled.unreleasableBuffer(Unpooled.wrappedBuffer("\r\n".getBytes(StandardCharsets.US_ASCII)));

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            REF_CNT_HANDLE = lookup.findVarHandle(MultipartBody.class, "refCnt", int.class);
            CLOSED_HANDLE = lookup.findVarHandle(MultipartBody.class, "closed", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final String boundary;
    private final ByteBuf trailerBuf;
    private final List<Part> parts;
    private volatile int refCnt = 1;

    @SuppressWarnings("unused")
    private volatile int closed = 0;

    private MultipartBody(String boundary, List<Part> parts) {
        this.boundary = boundary;
        this.parts = List.copyOf(parts);
        int boundaryBytes = ByteBufUtil.utf8Bytes(boundary);
        int trailerLen = 6 + boundaryBytes;
        ByteBuf trailer = Unpooled.buffer(trailerLen, trailerLen);
        trailer.writeByte('-').writeByte('-');
        writeUtf8Exact(trailer, boundary, boundaryBytes);
        trailer.writeByte('-').writeByte('-').writeByte('\r').writeByte('\n');
        this.trailerBuf = Unpooled.unreleasableBuffer(trailer);
    }

    private static void writeUtf8Exact(ByteBuf buf, String s, int byteLen) {
        if (byteLen == s.length()) {
            for (int i = 0; i < byteLen; i++) {
                buf.writeByte(s.charAt(i));
            }
        } else {
            ByteBufUtil.reserveAndWriteUtf8(buf, s, byteLen);
        }
    }

    private void checkOpen() {
        if (refCnt <= 0) {
            throw new IllegalStateException("MultipartBody has already been closed");
        }
    }

    @Nonnull
    @Override
    public MediaType contentType() {
        return MediaType.FORM;
    }

    @Nonnull
    @Override
    public String contentTypeHeader() {
        return HttpHeaderValues.MULTIPART_FORM_DATA + "; boundary=" + boundary;
    }

    @Nonnull
    public String getBoundary() {
        return boundary;
    }

    @Nonnull
    public List<Part> getParts() {
        return parts;
    }

    @Override
    public long contentLength() throws IOException {
        checkOpen();
        long total = 0;
        for (Part part : parts) {
            long bodyLength = part.body.contentLength();
            if (bodyLength < 0) {
                return -1;
            }
            total += part.headerBuf.readableBytes() + bodyLength + CRLF_BUF.readableBytes();
        }
        total += trailerBuf.readableBytes();
        return total;
    }

    @Nonnull
    @Override
    public ByteBuf getByteBuf(@Nonnull ByteBufAllocator allocator) throws IOException {
        Checks.notNull(allocator, "ByteBufAllocator");
        checkOpen();
        int maxComponents = Math.max(8, parts.size() * 3 + 1);
        CompositeByteBuf composite = allocator.compositeBuffer(maxComponents);
        try {
            for (Part part : parts) {
                composite.addComponent(true, part.headerBuf.retainedDuplicate());
                composite.addComponent(true, part.body.getByteBuf(allocator));
                composite.addComponent(true, CRLF_BUF.retainedDuplicate());
            }
            composite.addComponent(true, trailerBuf.retainedDuplicate());
            return composite;
        } catch (Throwable t) {
            composite.release();
            if (t instanceof IOException) {
                throw (IOException) t;
            }
            throw new IOException(t);
        }
    }

    @Override
    public void writeTo(@Nonnull OutputStream out) throws IOException {
        Checks.notNull(out, "OutputStream");
        checkOpen();
        for (Part part : parts) {
            ByteBuf hdr = part.headerBuf;
            hdr.getBytes(hdr.readerIndex(), out, hdr.readableBytes());
            part.body.writeTo(out);
            CRLF_BUF.getBytes(CRLF_BUF.readerIndex(), out, CRLF_BUF.readableBytes());
        }
        trailerBuf.getBytes(trailerBuf.readerIndex(), out, trailerBuf.readableBytes());
    }

    @Override
    public void writeTo(@Nonnull ByteBuf buffer) throws IOException {
        Checks.notNull(buffer, "ByteBuf");
        checkOpen();
        for (Part part : parts) {
            ByteBuf hdr = part.headerBuf;
            buffer.writeBytes(hdr, hdr.readerIndex(), hdr.readableBytes());
            part.body.writeTo(buffer);
            buffer.writeBytes(CRLF_BUF, CRLF_BUF.readerIndex(), CRLF_BUF.readableBytes());
        }
        buffer.writeBytes(trailerBuf, trailerBuf.readerIndex(), trailerBuf.readableBytes());
    }

    @Override
    public int refCnt() {
        return refCnt;
    }

    @Nonnull
    @Override
    public MultipartBody retain() {
        return retain(1);
    }

    @Nonnull
    @Override
    public MultipartBody retain(int increment) {
        Checks.check(increment > 0, "increment: %d (expected: > 0)", increment);
        while (true) {
            int current = refCnt;
            if (current <= 0) {
                throw new IllegalReferenceCountException(current, increment);
            }
            if (REF_CNT_HANDLE.compareAndSet(this, current, current + increment)) {
                return this;
            }
        }
    }

    @Nonnull
    @Override
    public MultipartBody touch() {
        return this;
    }

    @Nonnull
    @Override
    public MultipartBody touch(Object hint) {
        return this;
    }

    @Override
    public boolean release() {
        return release(1);
    }

    @Override
    public boolean release(int decrement) {
        Checks.check(decrement > 0, "decrement: %d (expected: > 0)", decrement);
        while (true) {
            int current = refCnt;
            if (current < decrement) {
                return true;
            }
            int next = current - decrement;
            if (REF_CNT_HANDLE.compareAndSet(this, current, next)) {
                if (next == 0) {
                    deallocate();
                    return true;
                }
                return false;
            }
        }
    }

    private void deallocate() {
        for (Part part : parts) {
            if (part.body instanceof ReferenceCounted refCounted) {
                ReferenceCountUtil.safeRelease(refCounted);
            } else if (part.body instanceof AutoCloseable closeable) {
                IOUtil.silentClose(closeable);
            }
        }
    }

    @Override
    public void close() {
        if (CLOSED_HANDLE.compareAndSet(this, 0, 1) && refCnt > 0) {
            release();
        }
    }

    public static class Part {
        final ByteBuf headerBuf;
        private final String name;
        private final String filename;
        private final RequestBody body;

        public Part(@Nonnull String name, @Nullable String filename, @Nonnull RequestBody body) {
            Checks.notNull(name, "Part name");
            Checks.notNull(body, "Part body");
            this.name = name;
            this.filename = filename;
            this.body = body;
            this.headerBuf = Unpooled.EMPTY_BUFFER;
        }

        Part(@Nonnull String name, @Nullable String filename, @Nonnull RequestBody body, @Nonnull String boundary) {
            Checks.notNull(name, "Part name");
            Checks.notNull(body, "Part body");
            this.name = name;
            this.filename = filename;
            this.body = body;
            this.headerBuf = buildHeaderBuf(name, filename, body.contentType(), boundary);
        }

        static ByteBuf buildHeaderBuf(
                @Nonnull String name,
                @Nullable String filename,
                @Nullable MediaType bodyType,
                @Nonnull String boundary) {
            int boundaryBytes = ByteBufUtil.utf8Bytes(boundary);
            int nameBytes = ByteBufUtil.utf8Bytes(name);
            int filenameBytes = filename != null ? ByteBufUtil.utf8Bytes(filename) : 0;
            String typeVal = bodyType != null ? bodyType.getValue() : null;
            int typeBytes = typeVal != null ? ByteBufUtil.utf8Bytes(typeVal) : 0;
            int exact = 2
                    + boundaryBytes
                    + 40
                    + nameBytes
                    + 1
                    + (filename != null ? 13 + filenameBytes + 1 : 0)
                    + 2
                    + (typeVal != null ? 14 + typeBytes + 2 : 0)
                    + 2;
            ByteBuf buf = Unpooled.buffer(exact, exact);
            buf.writeByte('-').writeByte('-');
            writeUtf8Exact(buf, boundary, boundaryBytes);
            writeAscii(buf, "\r\nContent-Disposition: form-data; name=\"");
            writeUtf8Exact(buf, name, nameBytes);
            buf.writeByte('"');
            if (filename != null) {
                writeAscii(buf, "; filename=\"");
                writeUtf8Exact(buf, filename, filenameBytes);
                buf.writeByte('"');
            }
            buf.writeByte('\r').writeByte('\n');
            if (typeVal != null) {
                writeAscii(buf, "Content-Type: ");
                writeUtf8Exact(buf, typeVal, typeBytes);
                buf.writeByte('\r').writeByte('\n');
            }
            buf.writeByte('\r').writeByte('\n');
            return Unpooled.unreleasableBuffer(buf);
        }

        private static void writeAscii(ByteBuf buf, String ascii) {
            for (int i = 0, n = ascii.length(); i < n; i++) {
                buf.writeByte(ascii.charAt(i));
            }
        }

        @Nonnull
        public String getName() {
            return name;
        }

        @Nullable
        public String getFilename() {
            return filename;
        }

        @Nonnull
        public RequestBody getBody() {
            return body;
        }
    }

    public static class Builder {
        private final String boundary;
        private final List<Part> parts = new ArrayList<>(4);

        public Builder() {
            this(Long.toHexString(ThreadLocalRandom.current().nextLong())
                    + Long.toHexString(ThreadLocalRandom.current().nextLong()));
        }

        public Builder(@Nonnull String boundary) {
            Checks.notNull(boundary, "Boundary");
            this.boundary = boundary;
        }

        @Nonnull
        public Builder addFormDataPart(@Nonnull String name, @Nonnull String value) {
            Checks.notNull(value, "Value");
            return addFormDataPart(
                    name,
                    null,
                    new ByteBufRequestBody(Unpooled.wrappedBuffer(value.getBytes(StandardCharsets.UTF_8)), null));
        }

        @Nonnull
        public Builder addFormDataPart(@Nonnull String name, @Nullable String filename, @Nonnull RequestBody body) {
            parts.add(new Part(name, filename, body, boundary));
            return this;
        }

        @Nonnull
        public Builder addPart(@Nonnull Part part) {
            Checks.notNull(part, "Part");
            if (part.headerBuf.readableBytes() == 0) {
                parts.add(new Part(part.name, part.filename, part.body, boundary));
            } else {
                parts.add(part);
            }
            return this;
        }

        @Nonnull
        public MultipartBody build() {
            return new MultipartBody(boundary, parts);
        }
    }
}
