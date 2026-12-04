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

import io.netty.buffer.ByteBuf;
import net.dv8tion.jda.api.audio.dave.PassthroughDaveSessionFactory;
import net.dv8tion.jda.internal.audio.AudioEncryption;
import net.dv8tion.jda.internal.audio.AudioPacket;
import net.dv8tion.jda.internal.audio.CryptoAdapter;
import net.dv8tion.jda.internal.audio.DaveCryptoAdapter;
import net.dv8tion.jda.internal.utils.ResizingByteBuf;
import net.dv8tion.jda.test.Constants;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

public class CryptoAdapterTest {
    private static final String TEST_PAYLOAD = "text";
    private static final char TEST_SEQ = 'a';
    private static final int TEST_TIMESTAMP = 1234;
    private static final int TEST_SSRC = 5678;
    private static final int TEST_EXTENSION = 0xBEDE;

    private static AudioPacket getMinimalPacket() {
        ByteBuffer rawPacket = ByteBuffer.allocate(12 + 4);

        rawPacket.put(AudioPacket.RTP_VERSION_PAD_EXTEND);
        rawPacket.put(AudioPacket.RTP_PAYLOAD_TYPE);
        rawPacket.putChar(TEST_SEQ);
        rawPacket.putInt(TEST_TIMESTAMP);
        rawPacket.putInt(TEST_SSRC);
        rawPacket.put(TEST_PAYLOAD.getBytes(StandardCharsets.UTF_8));

        return new AudioPacket(rawPacket.array());
    }

    private static AudioPacket getPacketWithExtension() {
        ByteBuffer rawPacket = ByteBuffer.allocate(16 + 4);

        rawPacket.put((byte) (AudioPacket.RTP_VERSION_PAD_EXTEND | 0x10));
        rawPacket.put(AudioPacket.RTP_PAYLOAD_TYPE);
        rawPacket.putChar(TEST_SEQ);
        rawPacket.putInt(TEST_TIMESTAMP);
        rawPacket.putInt(TEST_SSRC);
        rawPacket.putInt(TEST_EXTENSION);
        rawPacket.put(TEST_PAYLOAD.getBytes(StandardCharsets.UTF_8));

        return new AudioPacket(rawPacket.flip());
    }

    private static byte[] getKey() {
        byte[] key = new byte[32];
        ThreadLocalRandom.current().nextBytes(key);
        return key;
    }

    @EnumSource
    @ParameterizedTest
    void testMinimalRoundtrip(AudioEncryption encryption) {
        AudioPacket original = getMinimalPacket();
        byte[] key = getKey();

        CryptoAdapter adapter = getAdapter(encryption, key);
        doRoundTripAndAssertPayload(adapter, original);
    }

    @EnumSource
    @ParameterizedTest
    void testRoundtripWithExtension(AudioEncryption encryption) {
        AudioPacket original = getPacketWithExtension();
        byte[] key = getKey();

        CryptoAdapter adapter = getAdapter(encryption, key);
        doRoundTripAndAssertPayload(adapter, original);
    }

    @EnumSource
    @ParameterizedTest
    void testMinimalRoundtripNettyByteBuf(AudioEncryption encryption) {
        AudioPacket original = getMinimalPacket();
        byte[] key = getKey();

        CryptoAdapter adapter = getAdapter(encryption, key);
        doRoundTripNettyByteBufAndAssertPayload(adapter, original);
    }

    @EnumSource
    @ParameterizedTest
    void testRoundtripWithExtensionNettyByteBuf(AudioEncryption encryption) {
        AudioPacket original = getPacketWithExtension();
        byte[] key = getKey();

        CryptoAdapter adapter = getAdapter(encryption, key);
        doRoundTripNettyByteBufAndAssertPayload(adapter, original);
    }

    @EnumSource
    @ParameterizedTest
    void testMinimalRoundtripResizingByteBuf(AudioEncryption encryption) {
        AudioPacket original = getMinimalPacket();
        byte[] key = getKey();

        CryptoAdapter adapter = getAdapter(encryption, key);
        doRoundTripResizingByteBufAndAssertPayload(adapter, original);
    }

    @EnumSource
    @ParameterizedTest
    void testRoundtripWithExtensionResizingByteBuf(AudioEncryption encryption) {
        AudioPacket original = getPacketWithExtension();
        byte[] key = getKey();

        CryptoAdapter adapter = getAdapter(encryption, key);
        doRoundTripResizingByteBufAndAssertPayload(adapter, original);
    }

    private void doRoundTripResizingByteBufAndAssertPayload(CryptoAdapter adapter, AudioPacket original) {
        try (ResizingByteBuf buffer = new ResizingByteBuf(512);
                ResizingByteBuf decryptBuffer = new ResizingByteBuf(512)) {
            original.asEncryptedPacket(adapter, buffer);

            AudioPacket decrypted = new AudioPacket(buffer.buffer())
                    .asDecryptAudioPacket(adapter, Constants.MINN_USER_ID, decryptBuffer);
            assertThat(decrypted).isNotNull();

            byte[] payload = new byte[4];
            decrypted.getEncodedAudio().get(payload);

            assertThat(new String(payload, StandardCharsets.UTF_8)).isEqualTo(TEST_PAYLOAD);

            assertThat(decrypted.getSequence()).isEqualTo(TEST_SEQ);
            assertThat(decrypted.getTimestamp()).isEqualTo(TEST_TIMESTAMP);
            assertThat(decrypted.getSSRC()).isEqualTo(TEST_SSRC);
        }
    }

    private void doRoundTripNettyByteBufAndAssertPayload(CryptoAdapter adapter, AudioPacket original) {
        try (ResizingByteBuf buffer = new ResizingByteBuf(512);
                ResizingByteBuf decryptBuffer = new ResizingByteBuf(512)) {
            original.asEncryptedPacket(adapter, buffer);

            ByteBuf nettyBuf = buffer.buffer().retainedSlice();

            AudioPacket decrypted =
                    new AudioPacket(nettyBuf).asDecryptAudioPacket(adapter, Constants.MINN_USER_ID, decryptBuffer);
            nettyBuf.release();
            assertThat(decrypted).isNotNull();

            byte[] payload = new byte[4];
            decrypted.getEncodedAudio().get(payload);

            assertThat(new String(payload, StandardCharsets.UTF_8)).isEqualTo(TEST_PAYLOAD);

            assertThat(decrypted.getSequence()).isEqualTo(TEST_SEQ);
            assertThat(decrypted.getTimestamp()).isEqualTo(TEST_TIMESTAMP);
            assertThat(decrypted.getSSRC()).isEqualTo(TEST_SSRC);
        }
    }

    private CryptoAdapter getAdapter(AudioEncryption encryption, byte[] key) {
        return new DaveCryptoAdapter(
                CryptoAdapter.getAdapter(encryption, key),
                new PassthroughDaveSessionFactory()
                        .createDaveSession(null, Constants.BUTLER_USER_ID, Constants.CHANNEL_ID),
                0);
    }

    private void doRoundTripAndAssertPayload(CryptoAdapter adapter, AudioPacket original) {
        try (ResizingByteBuf buffer = new ResizingByteBuf(512);
                ResizingByteBuf decryptBuffer = new ResizingByteBuf(512)) {
            original.asEncryptedPacket(adapter, buffer);

            byte[] rawPacket = new byte[buffer.buffer().readableBytes()];
            buffer.buffer().getBytes(0, rawPacket);

            AudioPacket decrypted =
                    new AudioPacket(rawPacket).asDecryptAudioPacket(adapter, Constants.MINN_USER_ID, decryptBuffer);
            assertThat(decrypted).isNotNull();

            byte[] payload = new byte[4];
            decrypted.getEncodedAudio().get(payload);

            assertThat(new String(payload, StandardCharsets.UTF_8)).isEqualTo(TEST_PAYLOAD);

            assertThat(decrypted.getSequence()).isEqualTo(TEST_SEQ);
            assertThat(decrypted.getTimestamp()).isEqualTo(TEST_TIMESTAMP);
            assertThat(decrypted.getSSRC()).isEqualTo(TEST_SSRC);
        }
    }

    @EnumSource
    @ParameterizedTest
    void decryptReturnsFalseForTruncatedCiphertext(AudioEncryption encryption) {
        byte[] key = new byte[32];
        ThreadLocalRandom.current().nextBytes(key);
        CryptoAdapter adapter = CryptoAdapter.getAdapter(encryption, key);
        // 12-byte RTP header + 4-byte nonce suffix -> ciphertext length is 0 (< 16-byte AEAD tag)
        ByteBuffer truncated = ByteBuffer.allocate(16);
        truncated.position(12);
        try (ResizingByteBuf decrypted = new ResizingByteBuf(128)) {
            assertThat(adapter.decrypt((short) 0, Constants.MINN_USER_ID, truncated, decrypted))
                    .isFalse();
        } finally {
            adapter.release();
        }
    }

    @org.junit.jupiter.api.Test
    void xchacha20MatchesIetfTestVectors() {
        java.util.HexFormat hex = java.util.HexFormat.of();
        byte[] hKey = hex.parseHex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f");
        byte[] hNonce = hex.parseHex("000000090000004a0000000031415927");
        byte[] expectedSubkey = hex.parseHex("82413b4227b27bfed30e42508a877d73a0f9e4d58a74a853c12ec41326d3ecdc");
        assertThat(CryptoAdapter.XChaCha20Poly1305Adapter.hChaCha20(hKey, hNonce))
                .isEqualTo(expectedSubkey);

        byte[] key = hex.parseHex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f");
        byte[] nonce24 = hex.parseHex("404142434445464748494a4b4c4d4e4f5051525354555657");
        byte[] aad = hex.parseHex("50515253c0c1c2c3c4c5c6c7");
        byte[] plaintext =
                hex.parseHex("4c616469657320616e642047656e746c656d656e206f662074686520636c617373206f66202739393a204966"
                        + "204920636f756c64206f6666657220796f75206f6e6c79206f6e652074697020666f7220746865206675747572652c"
                        + "2073756e73637265656e20776f756c642062652069742e");
        byte[] expectedCtAndTag = hex.parseHex(
                "bd6d179d3e83d43b9576579493c0e939572a1700252bfaccbed2902c21396cbb731c7f1b0b4aa6440bf3a82f4eda"
                        + "7e39ae64c6708c54c216cb96b72e1213b4522f8c9ba40db5d945b11b69b982c1bb9e3f3fac2bc369488f76b23835"
                        + "65d3fff921f9664c97637da9768812f615c68b13b52e"
                        + "c0875924c1c7987947deafd8780acf49");

        CryptoAdapter.XChaCha20Poly1305Adapter adapter = new CryptoAdapter.XChaCha20Poly1305Adapter(key);
        ByteBuf out = io.netty.buffer.Unpooled.buffer(aad.length + expectedCtAndTag.length);
        try {
            out.writeBytes(aad);
            adapter.encryptWithNonce(out, ByteBuffer.wrap(plaintext), nonce24);
            byte[] actualCtAndTag = new byte[out.readableBytes() - aad.length];
            out.getBytes(aad.length, actualCtAndTag);
            assertThat(actualCtAndTag).isEqualTo(expectedCtAndTag);

            byte[] decrypted = adapter.decryptInternally(expectedCtAndTag, aad, nonce24);
            assertThat(decrypted).isEqualTo(plaintext);
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            out.release();
            adapter.release();
        }
    }
}
