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

package net.dv8tion.jda.internal.audio;

import io.github.lajczik.opus4j.Opus;
import io.github.lajczik.opus4j.OpusException;
import net.dv8tion.jda.api.audio.OpusPacket;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;

/**
 * Class that wraps functionality around the Opus decoder.
 */
public class Decoder {
    protected final ShortBuffer decodeBuffer =
            ByteBuffer.allocateDirect(4096 * 2).order(ByteOrder.nativeOrder()).asShortBuffer();
    protected int ssrc;
    protected char lastSeq;
    protected int lastTimestamp;
    protected long opusDecoder;
    protected ByteBuffer decodeInputBuffer = ByteBuffer.allocateDirect(1024);

    protected Decoder(int ssrc) {
        this.ssrc = ssrc;
        this.lastSeq = Character.MAX_VALUE;
        this.lastTimestamp = -1;

        this.opusDecoder = Opus.createDecoder(OpusPacket.OPUS_SAMPLE_RATE, OpusPacket.OPUS_CHANNEL_COUNT);
    }

    public boolean isInOrder(char newSeq) {
        return lastSeq == Character.MAX_VALUE || newSeq > lastSeq || lastSeq - newSeq > 10;
    }

    public boolean wasPacketLost(char newSeq) {
        return newSeq > lastSeq + 1;
    }

    public short[] decodeFromOpus(AudioPacket decryptedPacket) {
        if (decryptedPacket == null) {
            return decodeFromOpus((char) 0, -1, null);
        }
        return decodeFromOpus(
                decryptedPacket.getSequence(), decryptedPacket.getTimestamp(), decryptedPacket.getEncodedAudio());
    }

    public synchronized short[] decodeFromOpus(char sequence, int timestamp, ByteBuffer encodedAudio) {
        if (opusDecoder == 0L) {
            return null;
        }
        int result;
        decodeBuffer.clear();
        try {
            if (encodedAudio == null) // Flag for packet-loss
            {
                result = Opus.decode(opusDecoder, null, decodeBuffer, OpusPacket.OPUS_FRAME_SIZE, 0);
                lastSeq = Character.MAX_VALUE;
                lastTimestamp = -1;
            } else {
                this.lastSeq = sequence;
                this.lastTimestamp = timestamp;

                ByteBuffer directInput;
                if (encodedAudio.isDirect()) {
                    directInput = encodedAudio;
                } else {
                    int length = encodedAudio.remaining();
                    if (decodeInputBuffer.capacity() < length) {
                        decodeInputBuffer = ByteBuffer.allocateDirect(length);
                    }
                    decodeInputBuffer.clear();
                    decodeInputBuffer.put(encodedAudio.duplicate());
                    decodeInputBuffer.flip();
                    directInput = decodeInputBuffer;
                }
                result = Opus.decode(opusDecoder, directInput, decodeBuffer, OpusPacket.OPUS_FRAME_SIZE, 0);
            }
        } catch (OpusException ex) {
            handleDecodeError(ex.getErrorCode());
            return null;
        }

        // If we get a result that is less than 0, then there was an error. Return null as a
        // signifier.
        if (result < 0) {
            handleDecodeError(result);
            return null;
        }

        short[] audio = new short[result * 2];
        decodeBuffer.get(audio);
        return audio;
    }

    private void handleDecodeError(int result) {
        StringBuilder b = new StringBuilder("Decoder failed to decode audio from user with code ");
        switch (result) {
            case Opus.OPUS_BAD_ARG: // -1
                b.append("OPUS_BAD_ARG");
                break;
            case Opus.OPUS_BUFFER_TOO_SMALL: // -2
                b.append("OPUS_BUFFER_TOO_SMALL");
                break;
            case Opus.OPUS_INTERNAL_ERROR: // -3
                b.append("OPUS_INTERNAL_ERROR");
                break;
            case Opus.OPUS_INVALID_PACKET: // -4
                b.append("OPUS_INVALID_PACKET");
                break;
            case Opus.OPUS_UNIMPLEMENTED: // -5
                b.append("OPUS_UNIMPLEMENTED");
                break;
            case Opus.OPUS_INVALID_STATE: // -6
                b.append("OPUS_INVALID_STATE");
                break;
            case Opus.OPUS_ALLOC_FAIL: // -7
                b.append("OPUS_ALLOC_FAIL");
                break;
            default:
                b.append(result);
        }
        AudioConnection.LOG.debug("{}", b);
    }

    protected synchronized void close() {
        if (opusDecoder != 0L) {
            Opus.destroyDecoder(opusDecoder);
            opusDecoder = 0L;
        }
    }
}
