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
import io.netty.buffer.CompositeByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.ContinuationWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;

/**
 * Lightweight WebSocket frame aggregator that bypasses {@code MessageToMessageDecoder} /
 * {@code CodecOutputList} allocation overhead for unfragmented frames ({@code fin=true}).
 */
public final class FastWebSocketFrameAggregator extends ChannelInboundHandlerAdapter {
    private final int maxContentLength;
    private CompositeByteBuf cumulation;
    private boolean isText;
    private int rsv;

    public FastWebSocketFrameAggregator(int maxContentLength) {
        if (maxContentLength < 0) {
            throw new IllegalArgumentException("maxContentLength must be non-negative: " + maxContentLength);
        }
        this.maxContentLength = maxContentLength;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (!(msg instanceof WebSocketFrame frame)) {
            ctx.fireChannelRead(msg);
            return;
        }

        ByteBuf content = frame.content();
        if (cumulation == null) {
            if (frame.isFinalFragment()) {
                if (content.readableBytes() > maxContentLength) {
                    frame.release();
                    throw new TooLongFrameException("WebSocket frame length exceeded " + maxContentLength);
                }
                ctx.fireChannelRead(frame);
                return;
            }
            if (frame instanceof TextWebSocketFrame) {
                isText = true;
            } else if (frame instanceof BinaryWebSocketFrame) {
                isText = false;
            } else {
                // Control or unexpected frame without FIN: pass through unchanged
                ctx.fireChannelRead(frame);
                return;
            }
            if (content.readableBytes() > maxContentLength) {
                frame.release();
                throw new TooLongFrameException("WebSocket frame length exceeded " + maxContentLength);
            }
            rsv = frame.rsv();
            cumulation = ctx.alloc().compositeBuffer();
            cumulation.addComponent(true, content.retain());
            frame.release();
            return;
        }

        if (frame instanceof ContinuationWebSocketFrame) {
            long newSize = (long) cumulation.readableBytes() + content.readableBytes();
            if (newSize > maxContentLength) {
                resetCumulation();
                frame.release();
                throw new TooLongFrameException("Aggregated WebSocket frame length exceeded " + maxContentLength);
            }
            cumulation.addComponent(true, content.retain());
            boolean fin = frame.isFinalFragment();
            frame.release();
            if (fin) {
                CompositeByteBuf assembled = cumulation;
                cumulation = null;
                WebSocketFrame out = isText
                        ? new TextWebSocketFrame(true, rsv, assembled)
                        : new BinaryWebSocketFrame(true, rsv, assembled);
                ctx.fireChannelRead(out);
            }
            return;
        }

        // Control frame (Ping/Pong/Close) interleaved between fragments
        if (!(frame instanceof TextWebSocketFrame) && !(frame instanceof BinaryWebSocketFrame)) {
            ctx.fireChannelRead(frame);
            return;
        }

        // Unexpected new data frame before continuation finished: reset old state and handle cleanly
        resetCumulation();
        if (frame.content().readableBytes() > maxContentLength) {
            frame.release();
            throw new TooLongFrameException("Max frame length of " + maxContentLength + " has been exceeded.");
        }
        if (frame.isFinalFragment()) {
            ctx.fireChannelRead(frame);
            return;
        }
        isText = frame instanceof TextWebSocketFrame;
        rsv = frame.rsv();
        cumulation = ctx.alloc().compositeBuffer();
        cumulation.addComponent(true, content.retain());
        frame.release();
    }

    private void resetCumulation() {
        if (cumulation != null) {
            if (cumulation.refCnt() > 0) {
                cumulation.release();
            }
            cumulation = null;
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        resetCumulation();
        super.channelInactive(ctx);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
        resetCumulation();
        super.handlerRemoved(ctx);
    }
}
