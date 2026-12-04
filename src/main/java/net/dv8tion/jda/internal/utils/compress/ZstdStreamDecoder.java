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
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;

import java.nio.ByteBuffer;

/**
 * Zero-copy off-heap streaming Zstandard decoder for Discord Gateway websocket.
 * Uses zstd-jni direct buffer decompression without intermediate byte[] or String allocations.
 * <p>
 * Note: A continuous zstd stream context is maintained across frames for the lifetime
 * of the connection, matching Discord Gateway's zstd-stream specification.
 */
public class ZstdStreamDecoder extends ChannelInboundHandlerAdapter {
    private static final int DEFAULT_INITIAL_CAPACITY = 2048;
    private static final int CHUNK_SIZE = 8192;
    private static final int SCRATCH_OUTPUT_CAPACITY = 64 * 1024;
    private static final int MAX_INPUT_SCRATCH_CAPACITY = 64 * 1024;
    private static final int MAX_INITIAL_ALLOCATION = 2 * 1024 * 1024; // 2 MB initial allocation ceiling
    private static final int MAX_COMPRESSED_BUFFER_SIZE = 32 * 1024 * 1024; // 32 MB guard against oversized frames
    private static final int MAX_DECOMPRESSED_SIZE = 64 * 1024 * 1024; // 64 MB guard against compression bombs

    private static final ByteBuffer EMPTY_DIRECT_BUFFER =
            ByteBuffer.allocateDirect(0).asReadOnlyBuffer();

    private final int initialCapacity;
    private final ZstdDecompressCtx decompressCtx = new ZstdDecompressCtx();
    private ByteBuffer outScratch;
    private ByteBuffer inScratch;
    private ByteBuf pendingOut;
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
            scratch = ByteBuffer.allocateDirect(SCRATCH_OUTPUT_CAPACITY);
            this.outScratch = scratch;
        }
        scratch.clear();
        return scratch;
    }

    private ByteBuffer copyHeapToDirectScratch(ByteBuf content, int compressedLen) {
        ByteBuffer scratch = this.inScratch;
        if (scratch == null || scratch.capacity() < compressedLen) {
            int newCap =
                    Math.max(4096, Math.min(MAX_INPUT_SCRATCH_CAPACITY, Integer.highestOneBit(compressedLen) << 1));
            scratch = ByteBuffer.allocateDirect(Math.max(newCap, compressedLen));
            if (compressedLen <= MAX_INPUT_SCRATCH_CAPACITY) {
                this.inScratch = scratch;
            }
        }
        scratch.clear();
        scratch.limit(compressedLen);
        content.getBytes(content.readerIndex(), scratch);
        scratch.flip();
        return scratch;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof BinaryWebSocketFrame frame) {
            ByteBuf content = frame.content();
            if (!content.isReadable()) {
                frame.release();
                return;
            }

            ByteBuf directIn = null;
            ByteBuf out = null;
            try {
                int compressedLen = content.readableBytes();
                if (compressedLen > MAX_COMPRESSED_BUFFER_SIZE) {
                    reset();
                    ctx.close();
                    throw new IllegalStateException(
                            "Compressed frame exceeded maximum limit of " + MAX_COMPRESSED_BUFFER_SIZE + " bytes");
                }

                ByteBuffer singleSrc = null;
                ByteBuffer[] multiSrc = null;
                CompositeByteBuf compositeSrc = null;
                if (content instanceof CompositeByteBuf comp) {
                    compositeSrc = comp;
                } else if (content.isDirect()) {
                    if (content.nioBufferCount() == 1) {
                        singleSrc = content.internalNioBuffer(content.readerIndex(), compressedLen);
                    } else {
                        // Multi-chunk direct buffer: zero-copy access to underlying slices
                        multiSrc = content.nioBuffers();
                    }
                } else if (compressedLen <= MAX_INPUT_SCRATCH_CAPACITY) {
                    singleSrc = copyHeapToDirectScratch(content, compressedLen);
                } else {
                    // Huge heap buffer: copy to direct memory once as required by JNI
                    directIn = ctx.alloc().directBuffer(compressedLen);
                    directIn.writeBytes(content);
                    singleSrc = directIn.internalNioBuffer(directIn.readerIndex(), compressedLen);
                }

                ByteBuffer scratch = acquireOutScratch();
                this.pendingOut = null;
                this.pendingFinished = false;
                try {
                    if (singleSrc != null) {
                        decompressBuffer(ctx, compressedLen, scratch, singleSrc);
                    } else if (compositeSrc != null) {
                        for (int i = 0, n = compositeSrc.numComponents(); i < n; i++) {
                            ByteBuf component = compositeSrc.internalComponent(i);
                            int compLen = component.readableBytes();
                            if (compLen == 0) {
                                continue;
                            }
                            if (component.isDirect() && component.nioBufferCount() == 1) {
                                decompressBuffer(
                                        ctx,
                                        compressedLen,
                                        scratch,
                                        component.internalNioBuffer(component.readerIndex(), compLen));
                            } else if (!component.isDirect() && compLen <= MAX_INPUT_SCRATCH_CAPACITY) {
                                decompressBuffer(
                                        ctx, compressedLen, scratch, copyHeapToDirectScratch(component, compLen));
                            } else {
                                for (ByteBuffer srcNio : component.nioBuffers()) {
                                    decompressBuffer(ctx, compressedLen, scratch, srcNio);
                                }
                            }
                        }
                    } else if (multiSrc != null) {
                        for (ByteBuffer srcNio : multiSrc) {
                            decompressBuffer(ctx, compressedLen, scratch, srcNio);
                        }
                    }

                    // If scratch filled completely on the final input chunk, drain any remaining buffered output
                    while (!this.pendingFinished && !scratch.hasRemaining()) {
                        this.pendingOut = flushScratch(ctx, compressedLen, this.pendingOut, scratch);
                        int targetRemainingBefore = scratch.remaining();
                        this.pendingFinished =
                                decompressCtx.decompressDirectByteBufferStream(scratch, EMPTY_DIRECT_BUFFER);
                        int written = targetRemainingBefore - scratch.remaining();
                        if (written > 0) {
                            int totalOut = (this.pendingOut != null ? this.pendingOut.readableBytes() : 0)
                                    + scratch.position();
                            if (totalOut > MAX_DECOMPRESSED_SIZE) {
                                throw new IllegalStateException("Decompressed payload exceeded maximum limit of "
                                        + MAX_DECOMPRESSED_SIZE + " bytes");
                            }
                        } else {
                            break;
                        }
                    }

                    int remainingInScratch = scratch.position();
                    if (this.pendingOut == null) {
                        if (remainingInScratch > 0) {
                            scratch.flip();
                            this.pendingOut = ctx.alloc().heapBuffer(remainingInScratch);
                            this.pendingOut.writeBytes(scratch);
                        }
                    } else if (remainingInScratch > 0) {
                        this.pendingOut = flushScratch(ctx, compressedLen, this.pendingOut, scratch);
                    }

                    out = this.pendingOut;
                    this.pendingOut = null;
                } catch (Throwable t) {
                    if (this.pendingOut != null) {
                        this.pendingOut.release();
                        this.pendingOut = null;
                    }
                    reset();
                    ctx.close();
                    ctx.fireExceptionCaught(t);
                    return;
                }
            } finally {
                if (directIn != null) {
                    directIn.release();
                }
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

    private ByteBuf flushScratch(ChannelHandlerContext ctx, int compressedLen, ByteBuf out, ByteBuffer scratch) {
        scratch.flip();
        int bytes = scratch.remaining();
        if (bytes > 0) {
            if (out == null) {
                int minAlloc = Math.max(CHUNK_SIZE, initialCapacity);
                int estimated = Math.clamp(compressedLen * 3L, Math.max(bytes, minAlloc), MAX_DECOMPRESSED_SIZE);
                int allocSize = Math.min(estimated, MAX_INITIAL_ALLOCATION);
                out = ctx.alloc().heapBuffer(allocSize);
            }
            if (out.readableBytes() + bytes > MAX_DECOMPRESSED_SIZE) {
                throw new IllegalStateException(
                        "Decompressed payload exceeded maximum limit of " + MAX_DECOMPRESSED_SIZE + " bytes");
            }
            out.writeBytes(scratch);
        }
        scratch.clear();
        return out;
    }

    private void decompressBuffer(ChannelHandlerContext ctx, int compressedLen, ByteBuffer scratch, ByteBuffer srcNio) {
        if (!srcNio.hasRemaining()) {
            return;
        }
        boolean frameFinished = false;
        while (srcNio.hasRemaining()) {
            if (!scratch.hasRemaining()) {
                this.pendingOut = flushScratch(ctx, compressedLen, this.pendingOut, scratch);
            }
            int targetRemainingBefore = scratch.remaining();
            int srcRemainingBefore = srcNio.remaining();

            frameFinished = decompressCtx.decompressDirectByteBufferStream(scratch, srcNio);

            int written = targetRemainingBefore - scratch.remaining();
            int consumed = srcRemainingBefore - srcNio.remaining();

            if (written > 0) {
                int totalOut = (this.pendingOut != null ? this.pendingOut.readableBytes() : 0) + scratch.position();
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
        this.outScratch = null;
        this.inScratch = null;
        if (this.pendingOut != null) {
            if (this.pendingOut.refCnt() > 0) {
                this.pendingOut.release();
            }
            this.pendingOut = null;
        }
        try {
            decompressCtx.close();
        } catch (Exception ignored) {
        }
        super.handlerRemoved(ctx);
    }
}
