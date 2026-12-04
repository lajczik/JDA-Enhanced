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

package net.dv8tion.jda.test.audio;

import io.github.lajczik.opus4j.Opus;
import io.github.lajczik.opus4j.OpusDecoder;
import io.github.lajczik.opus4j.OpusEncoder;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import net.dv8tion.jda.api.audio.AudioNatives;
import net.dv8tion.jda.api.audio.OpusPacket;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;

import static org.assertj.core.api.Assertions.assertThat;

class OpusCodecTest {
    private static ShortBuffer createSinePcmFrame() {
        ShortBuffer pcm = ByteBuffer.allocateDirect(OpusPacket.OPUS_FRAME_SIZE * OpusPacket.OPUS_CHANNEL_COUNT * 2)
                .order(ByteOrder.nativeOrder())
                .asShortBuffer();
        for (int i = 0; i < OpusPacket.OPUS_FRAME_SIZE; i++) {
            short sample = (short) (Math.sin(2.0 * Math.PI * 440.0 * i / OpusPacket.OPUS_SAMPLE_RATE) * 12000.0);
            pcm.put(sample);
            pcm.put(sample);
        }
        pcm.flip();
        return pcm;
    }

    @Test
    void opus4jDirectBuffersAndByteBufferPcmRoundtripAndPlc() {
        int pcmBytes = OpusPacket.OPUS_FRAME_SIZE * OpusPacket.OPUS_CHANNEL_COUNT * Short.BYTES;
        long encoder =
                Opus.createEncoder(OpusPacket.OPUS_SAMPLE_RATE, OpusPacket.OPUS_CHANNEL_COUNT, Opus.APPLICATION_AUDIO);
        long decoder = Opus.createDecoder(OpusPacket.OPUS_SAMPLE_RATE, OpusPacket.OPUS_CHANNEL_COUNT);
        try {
            ShortBuffer pcmIn = createSinePcmFrame();
            ByteBuffer encoded = ByteBuffer.allocateDirect(4096);
            int encodedBytes = Opus.encode(encoder, pcmIn, OpusPacket.OPUS_FRAME_SIZE, encoded);
            assertThat(encodedBytes).isGreaterThan(0);

            encoded.position(0).limit(encodedBytes);
            ShortBuffer pcmOut = ByteBuffer.allocateDirect(pcmBytes)
                    .order(ByteOrder.nativeOrder())
                    .asShortBuffer();
            int decodedSamples = Opus.decode(decoder, encoded, pcmOut, OpusPacket.OPUS_FRAME_SIZE, 0);
            assertThat(decodedSamples).isEqualTo(OpusPacket.OPUS_FRAME_SIZE);

            // ByteBuffer PCM API added in opus4j 1.0.1
            ByteBuffer pcmBytesIn = ByteBuffer.allocateDirect(pcmBytes).order(ByteOrder.nativeOrder());
            pcmIn.rewind();
            pcmBytesIn.asShortBuffer().put(pcmIn);
            ByteBuffer encodedFromBytes = ByteBuffer.allocateDirect(4096);
            int encodedBytes2 = Opus.encode(encoder, pcmBytesIn, OpusPacket.OPUS_FRAME_SIZE, encodedFromBytes);
            assertThat(encodedBytes2).isGreaterThan(0);
            encodedFromBytes.position(0).limit(encodedBytes2);
            ByteBuffer pcmBytesOut = ByteBuffer.allocateDirect(pcmBytes).order(ByteOrder.nativeOrder());
            int decodedFromBytes = Opus.decode(decoder, encodedFromBytes, pcmBytesOut, OpusPacket.OPUS_FRAME_SIZE, 0);
            assertThat(decodedFromBytes).isEqualTo(OpusPacket.OPUS_FRAME_SIZE);

            // Packet Loss Concealment (null input)
            pcmOut.clear();
            int plcSamples = Opus.decode(decoder, null, pcmOut, OpusPacket.OPUS_FRAME_SIZE, 0);
            assertThat(plcSamples).isEqualTo(OpusPacket.OPUS_FRAME_SIZE);
        } finally {
            Opus.destroyEncoder(encoder);
            Opus.destroyDecoder(decoder);
        }
    }

    @Test
    void rawAddressRoundtripWithPooledNettyByteBufAndObjectWrappers() {
        int pcmBytes = OpusPacket.OPUS_FRAME_SIZE * OpusPacket.OPUS_CHANNEL_COUNT * Short.BYTES;
        ByteBuf pcmIn = PooledByteBufAllocator.DEFAULT.directBuffer(pcmBytes);
        ByteBuf packet = PooledByteBufAllocator.DEFAULT.directBuffer(Opus.MAX_PACKET_SIZE);
        ByteBuf pcmOut = PooledByteBufAllocator.DEFAULT.directBuffer(pcmBytes);
        try (OpusEncoder encoder = new OpusEncoder(
                        OpusPacket.OPUS_SAMPLE_RATE, OpusPacket.OPUS_CHANNEL_COUNT, Opus.APPLICATION_AUDIO);
                OpusDecoder decoder = new OpusDecoder(OpusPacket.OPUS_SAMPLE_RATE, OpusPacket.OPUS_CHANNEL_COUNT)) {
            assertThat(pcmIn.hasMemoryAddress()).isTrue();
            assertThat(packet.hasMemoryAddress()).isTrue();
            assertThat(pcmOut.hasMemoryAddress()).isTrue();

            ShortBuffer sine = createSinePcmFrame();
            byte[] raw = new byte[pcmBytes];
            ByteBuffer.wrap(raw).order(ByteOrder.nativeOrder()).asShortBuffer().put(sine);
            pcmIn.writeBytes(raw);

            int encodedLen = Opus.encodeAddress(
                    encoder.getHandle(),
                    pcmIn.memoryAddress() + pcmIn.readerIndex(),
                    OpusPacket.OPUS_FRAME_SIZE,
                    packet.memoryAddress() + packet.writerIndex(),
                    packet.writableBytes());
            assertThat(encodedLen).isGreaterThan(0);
            packet.writerIndex(packet.writerIndex() + encodedLen);

            int decodedSamples = Opus.decodeAddress(
                    decoder.getHandle(),
                    packet.memoryAddress() + packet.readerIndex(),
                    packet.readableBytes(),
                    pcmOut.memoryAddress() + pcmOut.writerIndex(),
                    OpusPacket.OPUS_FRAME_SIZE,
                    0);
            assertThat(decodedSamples).isEqualTo(OpusPacket.OPUS_FRAME_SIZE);
            pcmOut.writerIndex(pcmOut.writerIndex() + decodedSamples * OpusPacket.OPUS_CHANNEL_COUNT * Short.BYTES);
            assertThat(pcmOut.readableBytes()).isEqualTo(pcmBytes);
        } finally {
            pcmIn.release();
            packet.release();
            pcmOut.release();
        }
    }

    @Test
    void audioNativesSelectsFfmAndLibopus16() {
        assertThat(AudioNatives.ensureOpus()).isTrue();
        assertThat(AudioNatives.isAudioSupported()).isTrue();
        assertThat(Opus.getBackendName()).isEqualTo("FFM");
        assertThat(Opus.getVersionString()).contains("1.6");
    }
}
