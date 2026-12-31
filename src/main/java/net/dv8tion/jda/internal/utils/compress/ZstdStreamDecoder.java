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

package net.dv8tion.jda.internal.utils.compress;

import com.github.luben.zstd.ZstdDecompressCtx;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.buffer.UnpooledHeapByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Streaming Zstandard decoder for Discord Gateway websocket.
 * Uses heap-backed zstd-jni streaming decompression on reusable scratch buffers to avoid
 * off-heap {@link ByteBuffer} wrapper/FFM session allocations and pooled heap {@code PoolChunk}s.
 * <p>
 * Note: A continuous zstd stream context is maintained across frames for the lifetime
 * of the connection, matching Discord Gateway's zstd-stream specification.
 */
public class ZstdStreamDecoder extends ChannelInboundHandlerAdapter {
    private static final int DEFAULT_INITIAL_CAPACITY = 2048;
    private static final int CHUNK_SIZE = 8192;
    private static final int SCRATCH_OUTPUT_CAPACITY = 64 * 1024;
    private static final int MAX_INPUT_SCRATCH_CAPACITY = 64 * 1024;
    private static final int SMALL_OUT_ARRAY_SIZE = 4096;
    private static final int SMALL_OUT_POOL_SIZE = 16;
    private static final int MAX_INITIAL_ALLOCATION = 2 * 1024 * 1024; // 2 MB initial allocation ceiling
    private static final int MAX_COMPRESSED_BUFFER_SIZE = 32 * 1024 * 1024; // 32 MB guard against oversized frames
    private static final int MAX_DECOMPRESSED_SIZE = 64 * 1024 * 1024; // 64 MB guard against compression bombs

    private static final ByteBuffer EMPTY_HEAP_BUFFER = ByteBuffer.wrap(new byte[0]);
    private static final AtomicReferenceArray<byte[]> SMALL_OUT_POOL = new AtomicReferenceArray<>(SMALL_OUT_POOL_SIZE);

    private final int initialCapacity;
    private final ZstdDecompressCtx decompressCtx = new ZstdDecompressCtx();
    private byte[] outScratchBytes;
    private ByteBuffer outScratch;
    private byte[] inScratchBytes;
    private ByteBuffer inScratch;
    private byte[] pendingBytes;
    private int pendingLen;
    private boolean pendingFinished;

    public ZstdStreamDecoder() {
        this(DEFAULT_INITIAL_CAPACITY);
    }

    public ZstdStreamDecoder(int initialCapacity) {
        this.initialCapacity = initialCapacity;
    }

    private ByteBuffer acquireOutScratch() {
        ByteBuffer scratch = this.outScratch;
        if (scratch == null) {
            this.outScratchBytes = new byte[SCRATCH_OUTPUT_CAPACITY];
            scratch = ByteBuffer.wrap(this.outScratchBytes);
            this.outScratch = scratch;
        }
        scratch.clear();
        return scratch;
    }

    private ByteBuffer ensureInScratch(int needed) {
        ByteBuffer scratch = this.inScratch;
        int targetCap = Math.min(MAX_INPUT_SCRATCH_CAPACITY, Math.max(4096, needed));
        if (scratch == null || scratch.capacity() < targetCap) {
            int pow2 = Math.max(4096, Math.min(MAX_INPUT_SCRATCH_CAPACITY, Integer.highestOneBit(targetCap) << 1));
            this.inScratchBytes = new byte[Math.max(pow2, targetCap)];
            scratch = ByteBuffer.wrap(this.inScratchBytes);
            this.inScratch = scratch;
        }
        return scratch;
    }

    private static ByteBuf acquireSmallOutBuf(byte[] src, int len) {
        byte[] arr = null;
        for (int i = 0; i < SMALL_OUT_POOL_SIZE; i++) {
            if (SMALL_OUT_POOL.get(i) != null) {
                arr = SMALL_OUT_POOL.getAndSet(i, null);
                if (arr != null) {
                    break;
                }
            }
        }
        if (arr == null) {
            arr = new byte[SMALL_OUT_ARRAY_SIZE];
        }
        System.arraycopy(src, 0, arr, 0, len);
        return new RecyclableHeapByteBuf(arr, len);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof BinaryWebSocketFrame frame) {
            ByteBuf content = frame.content();
            if (!content.isReadable()) {
                frame.release();
                return;
            }

            ByteBuf out = null;
            try {
                int compressedLen = content.readableBytes();
                if (compressedLen > MAX_COMPRESSED_BUFFER_SIZE) {
                    reset();
                    ctx.close();
                    throw new IllegalStateException(
                            "Compressed frame exceeded maximum limit of " + MAX_COMPRESSED_BUFFER_SIZE + " bytes");
                }

                ByteBuffer scratch = acquireOutScratch();
                this.pendingBytes = null;
                this.pendingLen = 0;
                this.pendingFinished = false;
                try {
                    if (content instanceof CompositeByteBuf comp) {
                        for (int i = 0, n = comp.numComponents(); i < n; i++) {
                            ByteBuf component = comp.internalComponent(i);
                            int compLen = component.readableBytes();
                            if (compLen == 0) {
                                continue;
                            }
                            decompressByteBuf(compressedLen, scratch, component, component.readerIndex(), compLen);
                        }
                    } else {
                        decompressByteBuf(compressedLen, scratch, content, content.readerIndex(), compressedLen);
                    }

                    // If scratch filled completely on the final input chunk, drain any remaining buffered output
                    while (!this.pendingFinished && !scratch.hasRemaining()) {
                        flushScratch(compressedLen, scratch);
                        int targetRemainingBefore = scratch.remaining();
                        this.pendingFinished = decompressCtx.decompressByteBufferStream(scratch, EMPTY_HEAP_BUFFER);
                        int written = targetRemainingBefore - scratch.remaining();
                        if (written > 0) {
                            int totalOut = this.pendingLen + scratch.position();
                            if (totalOut > MAX_DECOMPRESSED_SIZE) {
                                throw new IllegalStateException("Decompressed payload exceeded maximum limit of "
                                        + MAX_DECOMPRESSED_SIZE + " bytes");
                            }
                        } else {
                            break;
                        }
                    }

                    int remainingInScratch = scratch.position();
                    if (this.pendingLen == 0) {
                        if (remainingInScratch > 0) {
                            if (remainingInScratch <= SMALL_OUT_ARRAY_SIZE) {
                                out = acquireSmallOutBuf(this.outScratchBytes, remainingInScratch);
                            } else {
                                out = Unpooled.wrappedBuffer(Arrays.copyOf(this.outScratchBytes, remainingInScratch));
                            }
                        }
                    } else {
                        if (remainingInScratch > 0) {
                            flushScratch(compressedLen, scratch);
                        }
                        byte[] resultBytes = this.pendingBytes;
                        int resultLen = this.pendingLen;
                        this.pendingBytes = null;
                        this.pendingLen = 0;
                        if (resultBytes.length - resultLen > (resultLen >>> 2)) {
                            resultBytes = Arrays.copyOf(resultBytes, resultLen);
                        }
                        out = Unpooled.wrappedBuffer(resultBytes, 0, resultLen);
                    }
                } catch (Throwable t) {
                    this.pendingBytes = null;
                    this.pendingLen = 0;
                    reset();
                    ctx.close();
                    ctx.fireExceptionCaught(t);
                    return;
                }
            } finally {
                frame.release();
            }

            if (out != null) {
                if (out.isReadable()) {
                    ctx.fireChannelRead(out);
                } else {
                    out.release();
                }
            }
        } else if (msg instanceof TextWebSocketFrame frame) {
            ByteBuf content = frame.content().retain();
            frame.release();
            ctx.fireChannelRead(content);
        } else {
            // Forward other frames (Ping, Pong, Close, Http Responses)
            ctx.fireChannelRead(msg);
        }
    }

    private void decompressByteBuf(int compressedLen, ByteBuffer scratch, ByteBuf buf, int offset, int length) {
        if (length <= 0) {
            return;
        }
        if (buf.hasArray()) {
            ByteBuffer srcHeap = ByteBuffer.wrap(buf.array(), buf.arrayOffset() + offset, length);
            decompressBuffer(compressedLen, scratch, srcHeap);
            return;
        }
        ByteBuffer inBuf = ensureInScratch(length);
        byte[] inBytes = this.inScratchBytes;
        int pos = 0;
        while (pos < length) {
            int chunk = Math.min(length - pos, MAX_INPUT_SCRATCH_CAPACITY);
            buf.getBytes(offset + pos, inBytes, 0, chunk);
            inBuf.clear();
            inBuf.limit(chunk);
            decompressBuffer(compressedLen, scratch, inBuf);
            pos += chunk;
        }
    }

    private void ensurePendingCapacity(int compressedLen, int needed) {
        byte[] buf = this.pendingBytes;
        if (buf == null) {
            int minAlloc = Math.max(CHUNK_SIZE, initialCapacity);
            int estimated = Math.clamp(compressedLen * 3L, Math.max(needed, minAlloc), MAX_DECOMPRESSED_SIZE);
            int allocSize = Math.min(estimated, MAX_INITIAL_ALLOCATION);
            this.pendingBytes = new byte[allocSize];
        } else if (needed > buf.length) {
            int grow = Math.min(Math.max(CHUNK_SIZE, buf.length), 1024 * 1024);
            int nextCap = Math.min(MAX_DECOMPRESSED_SIZE, Math.max(needed, buf.length + grow));
            this.pendingBytes = Arrays.copyOf(buf, nextCap);
        }
    }

    private void flushScratch(int compressedLen, ByteBuffer scratch) {
        int bytes = scratch.position();
        if (bytes > 0) {
            int total = this.pendingLen + bytes;
            if (total > MAX_DECOMPRESSED_SIZE) {
                throw new IllegalStateException(
                        "Decompressed payload exceeded maximum limit of " + MAX_DECOMPRESSED_SIZE + " bytes");
            }
            ensurePendingCapacity(compressedLen, total);
            System.arraycopy(this.outScratchBytes, 0, this.pendingBytes, this.pendingLen, bytes);
            this.pendingLen = total;
        }
        scratch.clear();
    }

    private void decompressBuffer(int compressedLen, ByteBuffer scratch, ByteBuffer srcHeap) {
        if (!srcHeap.hasRemaining()) {
            return;
        }
        boolean frameFinished = false;
        while (srcHeap.hasRemaining()) {
            if (!scratch.hasRemaining()) {
                flushScratch(compressedLen, scratch);
            }
            int targetRemainingBefore = scratch.remaining();
            int srcRemainingBefore = srcHeap.remaining();

            frameFinished = decompressCtx.decompressByteBufferStream(scratch, srcHeap);

            int written = targetRemainingBefore - scratch.remaining();
            int consumed = srcRemainingBefore - srcHeap.remaining();

            if (written > 0) {
                int totalOut = this.pendingLen + scratch.position();
                if (totalOut > MAX_DECOMPRESSED_SIZE) {
                    throw new IllegalStateException(
                            "Decompressed payload exceeded maximum limit of " + MAX_DECOMPRESSED_SIZE + " bytes");
                }
            }

            if (consumed == 0 && written == 0) {
                throw new IllegalStateException("Zstd decompression made no progress");
            }
        }
        this.pendingFinished = frameFinished;
    }

    public void reset() {
        try {
            decompressCtx.reset();
        } catch (Exception ignored) {
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        reset();
        super.channelInactive(ctx);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
        reset();
        this.outScratchBytes = null;
        this.outScratch = null;
        this.inScratchBytes = null;
        this.inScratch = null;
        this.pendingBytes = null;
        this.pendingLen = 0;
        try {
            decompressCtx.close();
        } catch (Exception ignored) {
        }
        super.handlerRemoved(ctx);
    }

    private static final class RecyclableHeapByteBuf extends UnpooledHeapByteBuf {
        private byte[] pooledArray;

        RecyclableHeapByteBuf(byte[] array, int length) {
            super(UnpooledByteBufAllocator.DEFAULT, array, array.length);
            setIndex(0, length);
            this.pooledArray = array;
        }

        @Override
        public ByteBuf capacity(int newCapacity) {
            if (newCapacity > maxCapacity() || newCapacity != array().length) {
                this.pooledArray = null;
            }
            return super.capacity(newCapacity);
        }

        @Override
        protected void deallocate() {
            super.deallocate();
            byte[] arr = this.pooledArray;
            this.pooledArray = null;
            if (arr != null && arr.length == SMALL_OUT_ARRAY_SIZE) {
                for (int i = 0; i < SMALL_OUT_POOL_SIZE; i++) {
                    if (SMALL_OUT_POOL.get(i) == null && SMALL_OUT_POOL.compareAndSet(i, null, arr)) {
                        return;
                    }
                }
            }
        }
    }
}
