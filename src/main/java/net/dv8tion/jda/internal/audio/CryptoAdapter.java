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

import io.netty.buffer.ByteBuf;
import net.dv8tion.jda.internal.utils.IOUtil;
import net.dv8tion.jda.internal.utils.ResizingByteBuf;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.Security;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.concurrent.ThreadLocalRandom;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public interface CryptoAdapter {
    String AES_GCM_NO_PADDING = "AES_256/GCM/NOPADDING";

    static AudioEncryption negotiate(EnumSet<AudioEncryption> supportedModes) {
        for (AudioEncryption mode : AudioEncryption.values()) {
            if (supportedModes.contains(mode) && isModeSupported(mode)) {
                return mode;
            }
        }

        return null;
    }

    static boolean isModeSupported(AudioEncryption mode) {
        switch (mode) {
            case AEAD_AES256_GCM_RTPSIZE:
                return Security.getAlgorithms("Cipher").contains(AES_GCM_NO_PADDING);
            case AEAD_XCHACHA20_POLY1305_RTPSIZE:
                return true;
            default:
                return false;
        }
    }

    static CryptoAdapter getAdapter(AudioEncryption mode, byte[] secretKey) {
        switch (mode) {
            case AEAD_AES256_GCM_RTPSIZE:
                return new CryptoAdapter.AES_GCM_Adapter(secretKey);
            case AEAD_XCHACHA20_POLY1305_RTPSIZE:
                return new XChaCha20Poly1305Adapter(secretKey);
            default:
                throw new IllegalStateException("Unsupported encryption mode: " + mode);
        }
    }

    AudioEncryption getMode();

    void encrypt(ResizingByteBuf output, ByteBuffer audio);

    boolean decrypt(short extensionLength, long userId, ByteBuffer packet, ResizingByteBuf decrypted);

    default void encrypt(ResizingByteBuf output, ByteBuf audio) {
        encrypt(output, audio.nioBuffer());
    }

    default boolean decrypt(short extensionLength, long userId, ByteBuf packet, ResizingByteBuf decrypted) {
        return decrypt(extensionLength, userId, packet.nioBuffer(), decrypted);
    }

    default void release() {}

    abstract class AbstractAaedAdapter implements CryptoAdapter {
        protected static final int nonceBytes = 4;

        protected final byte[] secretKey;
        protected final byte[] nonceBuffer;
        protected final byte[] decryptNonceBuffer;
        protected final byte[] encryptAadBuffer = new byte[12];
        protected final byte[] decryptAadBuffer = new byte[12];
        protected byte[] encryptPlaintextScratch;
        protected byte[] decryptCiphertextScratch;
        protected final int tagBytes;
        protected final int paddedNonceBytes;
        protected int encryptCounter;

        protected AbstractAaedAdapter(byte[] secretKey, int tagBytes, int paddedNonceBytes) {
            this.secretKey = secretKey;
            this.tagBytes = tagBytes;
            this.paddedNonceBytes = paddedNonceBytes;
            this.nonceBuffer = new byte[paddedNonceBytes];
            this.decryptNonceBuffer = new byte[paddedNonceBytes];
            this.encryptCounter = ThreadLocalRandom.current().nextInt(1, 514);
        }

        @Override
        public void encrypt(ResizingByteBuf output, ByteBuffer audio) {
            int minimumOutputSize = audio.remaining() + this.tagBytes + nonceBytes;

            output.ensureWritable(minimumOutputSize);
            IOUtil.setIntBigEndian(nonceBuffer, 0, encryptCounter);

            try {
                encryptInternally(output.buffer(), audio, nonceBuffer);
                output.buffer().writeInt(encryptCounter++);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public void encrypt(ResizingByteBuf output, ByteBuf audio) {
            int minimumOutputSize = audio.readableBytes() + this.tagBytes + nonceBytes;

            output.ensureWritable(minimumOutputSize);
            IOUtil.setIntBigEndian(nonceBuffer, 0, encryptCounter);

            try {
                encryptInternally(output.buffer(), audio, nonceBuffer);
                output.buffer().writeInt(encryptCounter++);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public boolean decrypt(short extensionLength, long userId, ByteBuffer packet, ResizingByteBuf decrypted) {
            try {
                int headerLength = packet.position();
                packet.position(0);
                byte[] associatedData = (headerLength == 12) ? decryptAadBuffer : new byte[headerLength];
                packet.get(associatedData, 0, headerLength);
                int cipherTextLen = packet.remaining() - nonceBytes;
                if (cipherTextLen < tagBytes) {
                    return false;
                }
                byte[] cipherText = decryptCiphertextScratch;
                if (cipherText == null || cipherText.length != cipherTextLen) {
                    cipherText = new byte[cipherTextLen];
                    decryptCiphertextScratch = cipherText;
                }
                packet.get(cipherText, 0, cipherTextLen);
                byte[] nonce = decryptNonceBuffer;
                Arrays.fill(nonce, (byte) 0);
                packet.get(nonce, 0, nonceBytes);
                byte[] output = decryptInternally(cipherText, associatedData, nonce);

                decrypted.prepareWrite(output.length);
                decrypted.buffer().writeBytes(output);

                return true;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public boolean decrypt(short extensionLength, long userId, ByteBuf packet, ResizingByteBuf decrypted) {
            try {
                int headerLength = packet.readerIndex();
                int cipherTextLength = packet.readableBytes() - nonceBytes;
                if (cipherTextLength < tagBytes) {
                    return false;
                }
                byte[] associatedData = (headerLength == 12) ? decryptAadBuffer : new byte[headerLength];
                packet.getBytes(0, associatedData, 0, headerLength);
                ByteBuf cipherText = packet.readSlice(cipherTextLength);
                byte[] nonce = decryptNonceBuffer;
                Arrays.fill(nonce, (byte) 0);
                packet.readBytes(nonce, 0, nonceBytes);
                byte[] output = decryptInternally(cipherText, associatedData, nonce);

                decrypted.prepareWrite(output.length);
                decrypted.buffer().writeBytes(output);

                return true;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        protected abstract void encryptInternally(ByteBuf output, ByteBuffer audio, byte[] nonce) throws Exception;

        protected void encryptInternally(ByteBuf output, ByteBuf audio, byte[] nonce) throws Exception {
            encryptInternally(output, audio.nioBuffer(), nonce);
        }

        protected abstract byte[] decryptInternally(byte[] cipherText, byte[] associatedData, byte[] nonce)
                throws Exception;

        protected byte[] decryptInternally(ByteBuf cipherText, byte[] associatedData, byte[] nonce) throws Exception {
            int len = cipherText.readableBytes();
            byte[] bytes = decryptCiphertextScratch;
            if (bytes == null || bytes.length != len) {
                bytes = new byte[len];
                decryptCiphertextScratch = bytes;
            }
            cipherText.readBytes(bytes);
            return decryptInternally(bytes, associatedData, nonce);
        }

        protected byte[] getAssociatedData(ByteBuf output) {
            int len = output.writerIndex();
            byte[] ad = (len == 12) ? encryptAadBuffer : new byte[len];
            output.getBytes(0, ad, 0, len);
            return ad;
        }

        protected int copyPlaintextToScratch(ByteBuffer audio) {
            int len = audio.remaining();
            byte[] plaintext = encryptPlaintextScratch;
            if (plaintext == null || plaintext.length < len) {
                plaintext = new byte[len];
                encryptPlaintextScratch = plaintext;
            }
            audio.get(plaintext, 0, len);
            return len;
        }

        protected int copyPlaintextToScratch(ByteBuf audio) {
            int len = audio.readableBytes();
            byte[] plaintext = encryptPlaintextScratch;
            if (plaintext == null || plaintext.length < len) {
                plaintext = new byte[len];
                encryptPlaintextScratch = plaintext;
            }
            audio.readBytes(plaintext, 0, len);
            return len;
        }

        protected byte[] getPlaintextCopy(ByteBuffer audio) {
            int len = audio.remaining();
            byte[] plaintext = encryptPlaintextScratch;
            if (plaintext == null || plaintext.length != len) {
                plaintext = new byte[len];
                encryptPlaintextScratch = plaintext;
            }
            audio.get(plaintext);
            return plaintext;
        }

        protected byte[] getPlaintextCopy(ByteBuf audio) {
            int len = audio.readableBytes();
            byte[] plaintext = encryptPlaintextScratch;
            if (plaintext == null || plaintext.length != len) {
                plaintext = new byte[len];
                encryptPlaintextScratch = plaintext;
            }
            audio.readBytes(plaintext);
            return plaintext;
        }
    }

    class AES_GCM_Adapter extends AbstractAaedAdapter implements CryptoAdapter {
        private final SecretKeySpec keySpec;
        private final Cipher encryptCipher;
        private final Cipher decryptCipher;
        private byte[] encryptOutputScratch;

        public AES_GCM_Adapter(byte[] secretKey) {
            super(secretKey, 16, 12);
            try {
                this.keySpec = new SecretKeySpec(secretKey, "AES");
                this.encryptCipher = Cipher.getInstance("AES/GCM/NoPadding");
                this.decryptCipher = Cipher.getInstance("AES/GCM/NoPadding");
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public AudioEncryption getMode() {
            return AudioEncryption.AEAD_AES256_GCM_RTPSIZE;
        }

        @Override
        protected void encryptInternally(ByteBuf output, ByteBuffer audio, byte[] nonce) throws Exception {
            if (output.nioBufferCount() == 1) {
                int outLen = audio.remaining() + tagBytes;
                int aadLen = output.writerIndex();
                output.ensureWritable(outLen);
                encryptCipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(128, nonce));
                encryptCipher.updateAAD(output.internalNioBuffer(0, aadLen));
                ByteBuffer dst = output.internalNioBuffer(aadLen, outLen);
                int written = encryptCipher.doFinal(audio, dst);
                output.writerIndex(aadLen + written);
                return;
            }
            int len = copyPlaintextToScratch(audio);
            encryptBytes(output, encryptPlaintextScratch, len, nonce);
        }

        @Override
        protected void encryptInternally(ByteBuf output, ByteBuf audio, byte[] nonce) throws Exception {
            if (output.nioBufferCount() == 1 && audio.nioBufferCount() == 1) {
                int outLen = audio.readableBytes() + tagBytes;
                int aadLen = output.writerIndex();
                output.ensureWritable(outLen);
                encryptCipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(128, nonce));
                encryptCipher.updateAAD(output.internalNioBuffer(0, aadLen));
                ByteBuffer src = audio.internalNioBuffer(audio.readerIndex(), audio.readableBytes());
                ByteBuffer dst = output.internalNioBuffer(aadLen, outLen);
                int written = encryptCipher.doFinal(src, dst);
                output.writerIndex(aadLen + written);
                return;
            }
            int len = copyPlaintextToScratch(audio);
            encryptBytes(output, encryptPlaintextScratch, len, nonce);
        }

        private void encryptBytes(ByteBuf output, byte[] plain, int plainLen, byte[] nonce) throws Exception {
            encryptCipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(128, nonce));
            encryptCipher.updateAAD(getAssociatedData(output));
            int outLen = plainLen + tagBytes;
            byte[] out = encryptOutputScratch;
            if (out == null || out.length < outLen) {
                out = new byte[outLen];
                encryptOutputScratch = out;
            }
            int written = encryptCipher.doFinal(plain, 0, plainLen, out, 0);
            output.writeBytes(out, 0, written);
        }

        @Override
        public boolean decrypt(short extensionLength, long userId, ByteBuffer packet, ResizingByteBuf decrypted) {
            try {
                int headerLength = packet.position();
                int origLimit = packet.limit();
                int cipherTextLen = (origLimit - headerLength) - nonceBytes;
                if (cipherTextLen < tagBytes) {
                    return false;
                }
                Arrays.fill(decryptNonceBuffer, (byte) 0);
                packet.position(headerLength + cipherTextLen);
                packet.get(decryptNonceBuffer, 0, nonceBytes);

                decryptCipher.init(Cipher.DECRYPT_MODE, keySpec, new GCMParameterSpec(128, decryptNonceBuffer));
                packet.limit(headerLength).position(0);
                decryptCipher.updateAAD(packet);

                packet.limit(headerLength + cipherTextLen).position(headerLength);
                int maxPlain = cipherTextLen - tagBytes;
                decrypted.prepareWrite(maxPlain);
                ByteBuffer dst = decrypted.nioBuffer(0, maxPlain);
                int written = decryptCipher.doFinal(packet, dst);
                decrypted.buffer().writerIndex(written);
                packet.limit(origLimit).position(origLimit);
                return true;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public boolean decrypt(short extensionLength, long userId, ByteBuf packet, ResizingByteBuf decrypted) {
            if (packet.nioBufferCount() == 1) {
                ByteBuffer nio = packet.nioBuffer(0, packet.writerIndex());
                nio.position(packet.readerIndex());
                return decrypt(extensionLength, userId, nio, decrypted);
            }
            return super.decrypt(extensionLength, userId, packet, decrypted);
        }

        @Override
        public byte[] decryptInternally(byte[] cipherText, byte[] associatedData, byte[] nonce) throws Exception {
            decryptCipher.init(Cipher.DECRYPT_MODE, keySpec, new GCMParameterSpec(128, nonce));
            decryptCipher.updateAAD(associatedData);
            return decryptCipher.doFinal(cipherText);
        }
    }

    class XChaCha20Poly1305Adapter extends AbstractAaedAdapter implements CryptoAdapter {
        private final int k0, k1, k2, k3, k4, k5, k6, k7;
        private final int[] subkey = new int[8];
        private final byte[] keystreamBlock = new byte[64];
        private final byte[] polyBlock = new byte[16];
        private final byte[] tagScratch = new byte[16];
        private long polyR0, polyR1, polyR2, polyR3, polyR4;
        private long polyS1, polyS2, polyS3, polyS4;
        private long polyH0, polyH1, polyH2, polyH3, polyH4;
        private int polyPad0, polyPad1, polyPad2, polyPad3;

        public XChaCha20Poly1305Adapter(byte[] secretKey) {
            super(secretKey, 16, 24);
            if (secretKey.length != 32) {
                throw new IllegalArgumentException("XChaCha20-Poly1305 key must be 32 bytes");
            }
            this.k0 = loadLittleEndian32(secretKey, 0);
            this.k1 = loadLittleEndian32(secretKey, 4);
            this.k2 = loadLittleEndian32(secretKey, 8);
            this.k3 = loadLittleEndian32(secretKey, 12);
            this.k4 = loadLittleEndian32(secretKey, 16);
            this.k5 = loadLittleEndian32(secretKey, 20);
            this.k6 = loadLittleEndian32(secretKey, 24);
            this.k7 = loadLittleEndian32(secretKey, 28);
        }

        public static byte[] hChaCha20(byte[] key, byte[] nonce16) {
            if (key.length != 32 || nonce16.length < 16) {
                throw new IllegalArgumentException("HChaCha20 requires 32-byte key and 16-byte nonce prefix");
            }
            int[] out = new int[8];
            hChaCha20(
                    loadLittleEndian32(key, 0),
                    loadLittleEndian32(key, 4),
                    loadLittleEndian32(key, 8),
                    loadLittleEndian32(key, 12),
                    loadLittleEndian32(key, 16),
                    loadLittleEndian32(key, 20),
                    loadLittleEndian32(key, 24),
                    loadLittleEndian32(key, 28),
                    nonce16,
                    out);
            byte[] bytes = new byte[32];
            for (int i = 0; i < 8; i++) {
                storeLittleEndian32(bytes, i * 4, out[i]);
            }
            return bytes;
        }

        private static int loadLittleEndian32(byte[] src, int off) {
            return (src[off] & 0xFF)
                    | ((src[off + 1] & 0xFF) << 8)
                    | ((src[off + 2] & 0xFF) << 16)
                    | ((src[off + 3] & 0xFF) << 24);
        }

        private static int loadLittleEndian32(ByteBuffer src, int off) {
            return (src.get(off) & 0xFF)
                    | ((src.get(off + 1) & 0xFF) << 8)
                    | ((src.get(off + 2) & 0xFF) << 16)
                    | ((src.get(off + 3) & 0xFF) << 24);
        }

        private static void storeLittleEndian32(byte[] dst, int off, int value) {
            dst[off] = (byte) value;
            dst[off + 1] = (byte) (value >>> 8);
            dst[off + 2] = (byte) (value >>> 16);
            dst[off + 3] = (byte) (value >>> 24);
        }

        private static void hChaCha20(
                int k0, int k1, int k2, int k3, int k4, int k5, int k6, int k7, byte[] nonce, int[] outSubkey8) {
            int x0 = 0x61707865;
            int x1 = 0x3320646e;
            int x2 = 0x79622d32;
            int x3 = 0x6b206574;
            int x4 = k0;
            int x5 = k1;
            int x6 = k2;
            int x7 = k3;
            int x8 = k4;
            int x9 = k5;
            int x10 = k6;
            int x11 = k7;
            int x12 = loadLittleEndian32(nonce, 0);
            int x13 = loadLittleEndian32(nonce, 4);
            int x14 = loadLittleEndian32(nonce, 8);
            int x15 = loadLittleEndian32(nonce, 12);

            for (int i = 0; i < 10; i++) {
                x0 += x4;
                x12 = Integer.rotateLeft(x12 ^ x0, 16);
                x8 += x12;
                x4 = Integer.rotateLeft(x4 ^ x8, 12);
                x0 += x4;
                x12 = Integer.rotateLeft(x12 ^ x0, 8);
                x8 += x12;
                x4 = Integer.rotateLeft(x4 ^ x8, 7);

                x1 += x5;
                x13 = Integer.rotateLeft(x13 ^ x1, 16);
                x9 += x13;
                x5 = Integer.rotateLeft(x5 ^ x9, 12);
                x1 += x5;
                x13 = Integer.rotateLeft(x13 ^ x1, 8);
                x9 += x13;
                x5 = Integer.rotateLeft(x5 ^ x9, 7);

                x2 += x6;
                x14 = Integer.rotateLeft(x14 ^ x2, 16);
                x10 += x14;
                x6 = Integer.rotateLeft(x6 ^ x10, 12);
                x2 += x6;
                x14 = Integer.rotateLeft(x14 ^ x2, 8);
                x10 += x14;
                x6 = Integer.rotateLeft(x6 ^ x10, 7);

                x3 += x7;
                x15 = Integer.rotateLeft(x15 ^ x3, 16);
                x11 += x15;
                x7 = Integer.rotateLeft(x7 ^ x11, 12);
                x3 += x7;
                x15 = Integer.rotateLeft(x15 ^ x3, 8);
                x11 += x15;
                x7 = Integer.rotateLeft(x7 ^ x11, 7);

                x0 += x5;
                x15 = Integer.rotateLeft(x15 ^ x0, 16);
                x10 += x15;
                x5 = Integer.rotateLeft(x5 ^ x10, 12);
                x0 += x5;
                x15 = Integer.rotateLeft(x15 ^ x0, 8);
                x10 += x15;
                x5 = Integer.rotateLeft(x5 ^ x10, 7);

                x1 += x6;
                x12 = Integer.rotateLeft(x12 ^ x1, 16);
                x11 += x12;
                x6 = Integer.rotateLeft(x6 ^ x11, 12);
                x1 += x6;
                x12 = Integer.rotateLeft(x12 ^ x1, 8);
                x11 += x12;
                x6 = Integer.rotateLeft(x6 ^ x11, 7);

                x2 += x7;
                x13 = Integer.rotateLeft(x13 ^ x2, 16);
                x8 += x13;
                x7 = Integer.rotateLeft(x7 ^ x8, 12);
                x2 += x7;
                x13 = Integer.rotateLeft(x13 ^ x2, 8);
                x8 += x13;
                x7 = Integer.rotateLeft(x7 ^ x8, 7);

                x3 += x4;
                x14 = Integer.rotateLeft(x14 ^ x3, 16);
                x9 += x14;
                x4 = Integer.rotateLeft(x4 ^ x9, 12);
                x3 += x4;
                x14 = Integer.rotateLeft(x14 ^ x3, 8);
                x9 += x14;
                x4 = Integer.rotateLeft(x4 ^ x9, 7);
            }

            outSubkey8[0] = x0;
            outSubkey8[1] = x1;
            outSubkey8[2] = x2;
            outSubkey8[3] = x3;
            outSubkey8[4] = x12;
            outSubkey8[5] = x13;
            outSubkey8[6] = x14;
            outSubkey8[7] = x15;
        }

        private void chacha20Block(int counter, int n1, int n2, byte[] out64, boolean initPolyOnly) {
            int s4 = subkey[0];
            int s5 = subkey[1];
            int s6 = subkey[2];
            int s7 = subkey[3];
            int s8 = subkey[4];
            int s9 = subkey[5];
            int s10 = subkey[6];
            int s11 = subkey[7];

            int x0 = 0x61707865;
            int x1 = 0x3320646e;
            int x2 = 0x79622d32;
            int x3 = 0x6b206574;
            int x4 = s4;
            int x5 = s5;
            int x6 = s6;
            int x7 = s7;
            int x8 = s8;
            int x9 = s9;
            int x10 = s10;
            int x11 = s11;
            int x12 = counter;
            int x13 = 0;
            int x14 = n1;
            int x15 = n2;

            for (int i = 0; i < 10; i++) {
                x0 += x4;
                x12 = Integer.rotateLeft(x12 ^ x0, 16);
                x8 += x12;
                x4 = Integer.rotateLeft(x4 ^ x8, 12);
                x0 += x4;
                x12 = Integer.rotateLeft(x12 ^ x0, 8);
                x8 += x12;
                x4 = Integer.rotateLeft(x4 ^ x8, 7);

                x1 += x5;
                x13 = Integer.rotateLeft(x13 ^ x1, 16);
                x9 += x13;
                x5 = Integer.rotateLeft(x5 ^ x9, 12);
                x1 += x5;
                x13 = Integer.rotateLeft(x13 ^ x1, 8);
                x9 += x13;
                x5 = Integer.rotateLeft(x5 ^ x9, 7);

                x2 += x6;
                x14 = Integer.rotateLeft(x14 ^ x2, 16);
                x10 += x14;
                x6 = Integer.rotateLeft(x6 ^ x10, 12);
                x2 += x6;
                x14 = Integer.rotateLeft(x14 ^ x2, 8);
                x10 += x14;
                x6 = Integer.rotateLeft(x6 ^ x10, 7);

                x3 += x7;
                x15 = Integer.rotateLeft(x15 ^ x3, 16);
                x11 += x15;
                x7 = Integer.rotateLeft(x7 ^ x11, 12);
                x3 += x7;
                x15 = Integer.rotateLeft(x15 ^ x3, 8);
                x11 += x15;
                x7 = Integer.rotateLeft(x7 ^ x11, 7);

                x0 += x5;
                x15 = Integer.rotateLeft(x15 ^ x0, 16);
                x10 += x15;
                x5 = Integer.rotateLeft(x5 ^ x10, 12);
                x0 += x5;
                x15 = Integer.rotateLeft(x15 ^ x0, 8);
                x10 += x15;
                x5 = Integer.rotateLeft(x5 ^ x10, 7);

                x1 += x6;
                x12 = Integer.rotateLeft(x12 ^ x1, 16);
                x11 += x12;
                x6 = Integer.rotateLeft(x6 ^ x11, 12);
                x1 += x6;
                x12 = Integer.rotateLeft(x12 ^ x1, 8);
                x11 += x12;
                x6 = Integer.rotateLeft(x6 ^ x11, 7);

                x2 += x7;
                x13 = Integer.rotateLeft(x13 ^ x2, 16);
                x8 += x13;
                x7 = Integer.rotateLeft(x7 ^ x8, 12);
                x2 += x7;
                x13 = Integer.rotateLeft(x13 ^ x2, 8);
                x8 += x13;
                x7 = Integer.rotateLeft(x7 ^ x8, 7);

                x3 += x4;
                x14 = Integer.rotateLeft(x14 ^ x3, 16);
                x9 += x14;
                x4 = Integer.rotateLeft(x4 ^ x9, 12);
                x3 += x4;
                x14 = Integer.rotateLeft(x14 ^ x3, 8);
                x9 += x14;
                x4 = Integer.rotateLeft(x4 ^ x9, 7);
            }

            x0 += 0x61707865;
            x1 += 0x3320646e;
            x2 += 0x79622d32;
            x3 += 0x6b206574;
            x4 += s4;
            x5 += s5;
            x6 += s6;
            x7 += s7;

            if (initPolyOnly) {
                long u0 = x0 & 0x0FFF_FFFFL;
                long u1 = x1 & 0x0FFF_FFFCL;
                long u2 = x2 & 0x0FFF_FFFCL;
                long u3 = x3 & 0x0FFF_FFFCL;
                polyR0 = u0 & 0x3FF_FFFFL;
                polyR1 = ((u0 >>> 26) | (u1 << 6)) & 0x3FF_FFFFL;
                polyR2 = ((u1 >>> 20) | (u2 << 12)) & 0x3FF_FFFFL;
                polyR3 = ((u2 >>> 14) | (u3 << 18)) & 0x3FF_FFFFL;
                polyR4 = (u3 >>> 8) & 0x3FF_FFFFL;
                polyS1 = polyR1 * 5L;
                polyS2 = polyR2 * 5L;
                polyS3 = polyR3 * 5L;
                polyS4 = polyR4 * 5L;
                polyH0 = 0L;
                polyH1 = 0L;
                polyH2 = 0L;
                polyH3 = 0L;
                polyH4 = 0L;
                polyPad0 = x4;
                polyPad1 = x5;
                polyPad2 = x6;
                polyPad3 = x7;
                return;
            }

            storeLittleEndian32(out64, 0, x0);
            storeLittleEndian32(out64, 4, x1);
            storeLittleEndian32(out64, 8, x2);
            storeLittleEndian32(out64, 12, x3);
            storeLittleEndian32(out64, 16, x4);
            storeLittleEndian32(out64, 20, x5);
            storeLittleEndian32(out64, 24, x6);
            storeLittleEndian32(out64, 28, x7);
            storeLittleEndian32(out64, 32, x8 + s8);
            storeLittleEndian32(out64, 36, x9 + s9);
            storeLittleEndian32(out64, 40, x10 + s10);
            storeLittleEndian32(out64, 44, x11 + s11);
            storeLittleEndian32(out64, 48, x12 + counter);
            storeLittleEndian32(out64, 52, x13);
            storeLittleEndian32(out64, 56, x14 + n1);
            storeLittleEndian32(out64, 60, x15 + n2);
        }

        private void initState(byte[] nonce24) {
            hChaCha20(k0, k1, k2, k3, k4, k5, k6, k7, nonce24, subkey);
            int n1 = loadLittleEndian32(nonce24, 16);
            int n2 = loadLittleEndian32(nonce24, 20);
            chacha20Block(0, n1, n2, null, true);
        }

        private void polyBlock(int w0, int w1, int w2, int w3, long hibit) {
            long m0 = w0 & 0xFFFF_FFFFL;
            long m1 = w1 & 0xFFFF_FFFFL;
            long m2 = w2 & 0xFFFF_FFFFL;
            long m3 = w3 & 0xFFFF_FFFFL;

            long h0 = polyH0 + (m0 & 0x3FF_FFFFL);
            long h1 = polyH1 + (((m0 >>> 26) | (m1 << 6)) & 0x3FF_FFFFL);
            long h2 = polyH2 + (((m1 >>> 20) | (m2 << 12)) & 0x3FF_FFFFL);
            long h3 = polyH3 + (((m2 >>> 14) | (m3 << 18)) & 0x3FF_FFFFL);
            long h4 = polyH4 + ((m3 >>> 8) | hibit);

            long r0 = polyR0, r1 = polyR1, r2 = polyR2, r3 = polyR3, r4 = polyR4;
            long s1 = polyS1, s2 = polyS2, s3 = polyS3, s4 = polyS4;

            long d0 = h0 * r0 + h1 * s4 + h2 * s3 + h3 * s2 + h4 * s1;
            long d1 = h0 * r1 + h1 * r0 + h2 * s4 + h3 * s3 + h4 * s2;
            long d2 = h0 * r2 + h1 * r1 + h2 * r0 + h3 * s4 + h4 * s3;
            long d3 = h0 * r3 + h1 * r2 + h2 * r1 + h3 * r0 + h4 * s4;
            long d4 = h0 * r4 + h1 * r3 + h2 * r2 + h3 * r1 + h4 * r0;

            long c = d0 >>> 26;
            h0 = d0 & 0x3FF_FFFFL;
            d1 += c;
            c = d1 >>> 26;
            h1 = d1 & 0x3FF_FFFFL;
            d2 += c;
            c = d2 >>> 26;
            h2 = d2 & 0x3FF_FFFFL;
            d3 += c;
            c = d3 >>> 26;
            h3 = d3 & 0x3FF_FFFFL;
            d4 += c;
            c = d4 >>> 26;
            h4 = d4 & 0x3FF_FFFFL;
            h0 += c * 5L;
            c = h0 >>> 26;
            h0 &= 0x3FF_FFFFL;
            h1 += c;

            polyH0 = h0;
            polyH1 = h1;
            polyH2 = h2;
            polyH3 = h3;
            polyH4 = h4;
        }

        private void polyUpdatePaddedBytes(byte[] data, int off, int len) {
            int end = off + len;
            while (off + 16 <= end) {
                polyBlock(
                        loadLittleEndian32(data, off),
                        loadLittleEndian32(data, off + 4),
                        loadLittleEndian32(data, off + 8),
                        loadLittleEndian32(data, off + 12),
                        1L << 24);
                off += 16;
            }
            int rem = end - off;
            if (rem > 0) {
                Arrays.fill(polyBlock, (byte) 0);
                System.arraycopy(data, off, polyBlock, 0, rem);
                polyBlock(
                        loadLittleEndian32(polyBlock, 0),
                        loadLittleEndian32(polyBlock, 4),
                        loadLittleEndian32(polyBlock, 8),
                        loadLittleEndian32(polyBlock, 12),
                        1L << 24);
            }
        }

        private void polyUpdatePaddedByteBuf(ByteBuf buf, int off, int len) {
            int end = off + len;
            while (off + 16 <= end) {
                polyBlock(
                        buf.getIntLE(off),
                        buf.getIntLE(off + 4),
                        buf.getIntLE(off + 8),
                        buf.getIntLE(off + 12),
                        1L << 24);
                off += 16;
            }
            int rem = end - off;
            if (rem > 0) {
                Arrays.fill(polyBlock, (byte) 0);
                buf.getBytes(off, polyBlock, 0, rem);
                polyBlock(
                        loadLittleEndian32(polyBlock, 0),
                        loadLittleEndian32(polyBlock, 4),
                        loadLittleEndian32(polyBlock, 8),
                        loadLittleEndian32(polyBlock, 12),
                        1L << 24);
            }
        }

        private void polyUpdatePaddedByteBuffer(ByteBuffer buf, int off, int len) {
            int end = off + len;
            while (off + 16 <= end) {
                polyBlock(
                        loadLittleEndian32(buf, off),
                        loadLittleEndian32(buf, off + 4),
                        loadLittleEndian32(buf, off + 8),
                        loadLittleEndian32(buf, off + 12),
                        1L << 24);
                off += 16;
            }
            int rem = end - off;
            if (rem > 0) {
                Arrays.fill(polyBlock, (byte) 0);
                for (int i = 0; i < rem; i++) {
                    polyBlock[i] = buf.get(off + i);
                }
                polyBlock(
                        loadLittleEndian32(polyBlock, 0),
                        loadLittleEndian32(polyBlock, 4),
                        loadLittleEndian32(polyBlock, 8),
                        loadLittleEndian32(polyBlock, 12),
                        1L << 24);
            }
        }

        private void polyFinishLengthsAndComputeTag(int aadLen, int ctLen) {
            polyBlock(aadLen, 0, ctLen, 0, 1L << 24);

            long h0 = polyH0, h1 = polyH1, h2 = polyH2, h3 = polyH3, h4 = polyH4;
            long c = h1 >>> 26;
            h1 &= 0x3FF_FFFFL;
            h2 += c;
            c = h2 >>> 26;
            h2 &= 0x3FF_FFFFL;
            h3 += c;
            c = h3 >>> 26;
            h3 &= 0x3FF_FFFFL;
            h4 += c;
            c = h4 >>> 26;
            h4 &= 0x3FF_FFFFL;
            h0 += c * 5L;
            c = h0 >>> 26;
            h0 &= 0x3FF_FFFFL;
            h1 += c;

            long g0 = h0 + 5L;
            c = g0 >>> 26;
            g0 &= 0x3FF_FFFFL;
            long g1 = h1 + c;
            c = g1 >>> 26;
            g1 &= 0x3FF_FFFFL;
            long g2 = h2 + c;
            c = g2 >>> 26;
            g2 &= 0x3FF_FFFFL;
            long g3 = h3 + c;
            c = g3 >>> 26;
            g3 &= 0x3FF_FFFFL;
            long g4 = h4 + c - (1L << 26);

            long mask = (g4 >>> 63) - 1L;
            g0 &= mask;
            g1 &= mask;
            g2 &= mask;
            g3 &= mask;
            g4 &= mask;
            mask = ~mask;
            h0 = (h0 & mask) | g0;
            h1 = (h1 & mask) | g1;
            h2 = (h2 & mask) | g2;
            h3 = (h3 & mask) | g3;
            h4 = (h4 & mask) | g4;

            long f0 = (h0 | (h1 << 26)) & 0xFFFF_FFFFL;
            long f1 = ((h1 >>> 6) | (h2 << 20)) & 0xFFFF_FFFFL;
            long f2 = ((h2 >>> 12) | (h3 << 14)) & 0xFFFF_FFFFL;
            long f3 = ((h3 >>> 18) | (h4 << 8)) & 0xFFFF_FFFFL;

            f0 += (polyPad0 & 0xFFFF_FFFFL);
            f1 += (polyPad1 & 0xFFFF_FFFFL) + (f0 >>> 32);
            f2 += (polyPad2 & 0xFFFF_FFFFL) + (f1 >>> 32);
            f3 += (polyPad3 & 0xFFFF_FFFFL) + (f2 >>> 32);

            storeLittleEndian32(tagScratch, 0, (int) f0);
            storeLittleEndian32(tagScratch, 4, (int) f1);
            storeLittleEndian32(tagScratch, 8, (int) f2);
            storeLittleEndian32(tagScratch, 12, (int) f3);
        }

        private void xorChaCha20Stream(ByteBuffer src, ByteBuf dst, int n1, int n2) {
            int rem = src.remaining();
            int counter = 1;
            while (rem > 0) {
                chacha20Block(counter++, n1, n2, keystreamBlock, false);
                int chunk = Math.min(64, rem);
                for (int i = 0; i < chunk; i++) {
                    dst.writeByte(src.get() ^ keystreamBlock[i]);
                }
                rem -= chunk;
            }
        }

        private void xorChaCha20Stream(ByteBuf src, ByteBuf dst, int n1, int n2) {
            int rem = src.readableBytes();
            int counter = 1;
            while (rem > 0) {
                chacha20Block(counter++, n1, n2, keystreamBlock, false);
                int chunk = Math.min(64, rem);
                for (int i = 0; i < chunk; i++) {
                    dst.writeByte(src.readByte() ^ keystreamBlock[i]);
                }
                rem -= chunk;
            }
        }

        private void xorChaCha20Decrypt(ByteBuffer src, int srcOff, int len, ByteBuf dst, int n1, int n2) {
            int rem = len;
            int counter = 1;
            int pos = srcOff;
            while (rem > 0) {
                chacha20Block(counter++, n1, n2, keystreamBlock, false);
                int chunk = Math.min(64, rem);
                for (int i = 0; i < chunk; i++) {
                    dst.writeByte(src.get(pos + i) ^ keystreamBlock[i]);
                }
                pos += chunk;
                rem -= chunk;
            }
        }

        @Override
        public AudioEncryption getMode() {
            return AudioEncryption.AEAD_XCHACHA20_POLY1305_RTPSIZE;
        }

        public void encryptWithNonce(ByteBuf output, ByteBuffer audio, byte[] nonce) {
            encryptInternally(output, audio, nonce);
        }

        @Override
        protected void encryptInternally(ByteBuf output, ByteBuffer audio, byte[] nonce) {
            initState(nonce);
            int aadLen = output.writerIndex();
            int ctStart = aadLen;
            int ptLen = audio.remaining();
            polyUpdatePaddedByteBuf(output, 0, aadLen);

            int n1 = loadLittleEndian32(nonce, 16);
            int n2 = loadLittleEndian32(nonce, 20);
            output.ensureWritable(ptLen + tagBytes);
            xorChaCha20Stream(audio, output, n1, n2);

            polyUpdatePaddedByteBuf(output, ctStart, ptLen);
            polyFinishLengthsAndComputeTag(aadLen, ptLen);
            output.writeBytes(tagScratch, 0, 16);
        }

        @Override
        protected void encryptInternally(ByteBuf output, ByteBuf audio, byte[] nonce) {
            initState(nonce);
            int aadLen = output.writerIndex();
            int ctStart = aadLen;
            int ptLen = audio.readableBytes();
            polyUpdatePaddedByteBuf(output, 0, aadLen);

            int n1 = loadLittleEndian32(nonce, 16);
            int n2 = loadLittleEndian32(nonce, 20);
            output.ensureWritable(ptLen + tagBytes);
            xorChaCha20Stream(audio, output, n1, n2);

            polyUpdatePaddedByteBuf(output, ctStart, ptLen);
            polyFinishLengthsAndComputeTag(aadLen, ptLen);
            output.writeBytes(tagScratch, 0, 16);
        }

        @Override
        public boolean decrypt(short extensionLength, long userId, ByteBuffer packet, ResizingByteBuf decrypted) {
            try {
                int headerLength = packet.position();
                int origLimit = packet.limit();
                int cipherTextLen = (origLimit - headerLength) - nonceBytes;
                if (cipherTextLen < tagBytes) {
                    return false;
                }
                Arrays.fill(decryptNonceBuffer, (byte) 0);
                packet.position(headerLength + cipherTextLen);
                packet.get(decryptNonceBuffer, 0, nonceBytes);
                packet.position(origLimit);

                int payloadLen = cipherTextLen - tagBytes;
                initState(decryptNonceBuffer);
                polyUpdatePaddedByteBuffer(packet, 0, headerLength);
                polyUpdatePaddedByteBuffer(packet, headerLength, payloadLen);
                polyFinishLengthsAndComputeTag(headerLength, payloadLen);

                int tagOff = headerLength + payloadLen;
                int diff = 0;
                for (int i = 0; i < 16; i++) {
                    diff |= (packet.get(tagOff + i) ^ tagScratch[i]) & 0xFF;
                }
                if (diff != 0) {
                    throw new AEADBadTagException("Tag mismatch");
                }

                decrypted.prepareWrite(payloadLen);
                int n1 = loadLittleEndian32(decryptNonceBuffer, 16);
                int n2 = loadLittleEndian32(decryptNonceBuffer, 20);
                xorChaCha20Decrypt(packet, headerLength, payloadLen, decrypted.buffer(), n1, n2);
                return true;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public boolean decrypt(short extensionLength, long userId, ByteBuf packet, ResizingByteBuf decrypted) {
            if (packet.nioBufferCount() == 1) {
                ByteBuffer nio = packet.nioBuffer(0, packet.writerIndex());
                nio.position(packet.readerIndex());
                return decrypt(extensionLength, userId, nio, decrypted);
            }
            return super.decrypt(extensionLength, userId, packet, decrypted);
        }

        @Override
        public byte[] decryptInternally(byte[] cipherText, byte[] associatedData, byte[] nonce) throws Exception {
            if (cipherText.length < tagBytes) {
                throw new AEADBadTagException("Ciphertext too short");
            }
            int payloadLen = cipherText.length - tagBytes;
            initState(nonce);
            polyUpdatePaddedBytes(associatedData, 0, associatedData.length);
            polyUpdatePaddedBytes(cipherText, 0, payloadLen);
            polyFinishLengthsAndComputeTag(associatedData.length, payloadLen);

            int diff = 0;
            for (int i = 0; i < 16; i++) {
                diff |= (cipherText[payloadLen + i] ^ tagScratch[i]) & 0xFF;
            }
            if (diff != 0) {
                throw new AEADBadTagException("Tag mismatch");
            }

            byte[] plain = new byte[payloadLen];
            int n1 = loadLittleEndian32(nonce, 16);
            int n2 = loadLittleEndian32(nonce, 20);
            int off = 0;
            int counter = 1;
            while (off < payloadLen) {
                chacha20Block(counter++, n1, n2, keystreamBlock, false);
                int chunk = Math.min(64, payloadLen - off);
                for (int i = 0; i < chunk; i++) {
                    plain[off + i] = (byte) (cipherText[off + i] ^ keystreamBlock[i]);
                }
                off += chunk;
            }
            return plain;
        }
    }
}
