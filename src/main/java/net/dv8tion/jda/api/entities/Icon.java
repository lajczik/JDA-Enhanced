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

package net.dv8tion.jda.api.entities;

import io.netty.buffer.ByteBuf;
import net.dv8tion.jda.api.managers.AccountManager;
import net.dv8tion.jda.api.utils.NettyConfig;
import net.dv8tion.jda.internal.utils.Checks;
import net.dv8tion.jda.internal.utils.IOUtil;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import javax.annotation.Nonnull;

/**
 * Icon containing a base64 encoded jpeg/png/gif/gifv image.
 * <br>Used to represent various base64 images in the Discord api.
 * <br>Example: {@link AccountManager#setAvatar(Icon)}.
 *
 * @see #from(File)
 * @see #from(byte[])
 * @see #from(InputStream)
 * @see #from(File, IconType)
 * @see #from(byte[], IconType)
 * @see #from(InputStream, IconType)
 */
public class Icon {
    private static final byte[] BASE64_ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".getBytes(StandardCharsets.US_ASCII);

    protected final String encoding;

    protected Icon(@Nonnull IconType type, @Nonnull String base64Encoding) {
        // Note: the usage of `image/jpeg` does not mean png/gif are not supported!
        this.encoding = type.getHeader() + base64Encoding;
    }

    private Icon(@Nonnull String fullEncoding) {
        this.encoding = fullEncoding;
    }

    /**
     * Creates an {@link Icon Icon} with the specified {@link File}.
     * <br>We here read the specified File and forward the retrieved byte data to {@link #from(byte[], IconType)}.
     *
     * @param  file
     *         An existing, not-null file.
     *
     * @throws IllegalArgumentException
     *         if the provided file is null, does not exist, or has an unsupported extension
     * @throws IOException
     *         if there is a problem while reading the file.
     *
     * @return An Icon instance representing the specified File
     */
    @Nonnull
    public static Icon from(@Nonnull File file) throws IOException {
        Checks.notNull(file, "Provided File");
        String fileName = file.getName();
        int index = fileName.lastIndexOf('.');
        if (index < 0) {
            return from(file, IconType.JPEG);
        }
        String ext = fileName.substring(index + 1);
        IconType type = IconType.fromExtension(ext);
        return from(file, type);
    }

    /**
     * Creates an {@link Icon Icon} with the specified {@link InputStream}.
     * <br>We here read the specified InputStream and forward the retrieved byte data to {@link #from(byte[], IconType)}.
     * This will use {@link Icon.IconType#JPEG} but discord is capable for
     * interpreting other types correctly either way.
     *
     * @param  stream
     *         A not-null InputStream.
     *
     * @throws IllegalArgumentException
     *         if the provided stream is null
     * @throws IOException
     *         If the first byte cannot be read for any reason other than the end of the file,
     *         if the input stream has been closed, or if some other I/O error occurs.
     *
     * @return An Icon instance representing the specified InputStream
     */
    @Nonnull
    public static Icon from(@Nonnull InputStream stream) throws IOException {
        return from(stream, IconType.JPEG);
    }

    /**
     * Creates an {@link Icon Icon} with the specified image data.
     * This will use {@link Icon.IconType#JPEG} but discord is capable for
     * interpreting other types correctly either way.
     *
     * @param  data
     *         not-null image data bytes.
     *
     * @throws IllegalArgumentException
     *         if the provided data is null
     *
     * @return An Icon instance representing the specified image data
     */
    @Nonnull
    public static Icon from(@Nonnull byte[] data) {
        return from(data, IconType.JPEG);
    }

    /**
     * Creates an {@link Icon Icon} with the specified {@link File}.
     * <br>We here read the specified File and forward the retrieved byte data to {@link #from(byte[], IconType)}.
     *
     * @param  file
     *         An existing, not-null file.
     * @param  type
     *         The type of image
     *
     * @throws IllegalArgumentException
     *         if the provided file is either null or does not exist
     * @throws IOException
     *         if there is a problem while reading the file.
     *
     * @return An Icon instance representing the specified File
     */
    @Nonnull
    public static Icon from(@Nonnull File file, @Nonnull IconType type) throws IOException {
        Checks.notNull(file, "Provided File");
        Checks.notNull(type, "IconType");
        Checks.check(file.exists(), "Provided file does not exist!");

        ByteBuf buf = IOUtil.readIntoByteBuf(new FileInputStream(file), NettyConfig.getGlobalAllocator());
        return from(buf, type);
    }

    /**
     * Creates an {@link Icon Icon} with the specified {@link InputStream}.
     * <br>We here read the specified InputStream and forward the retrieved byte data to {@link #from(byte[], IconType)}.
     *
     * @param  stream
     *         A not-null InputStream.
     * @param  type
     *         The type of image
     *
     * @throws IllegalArgumentException
     *         if the provided stream is null
     * @throws IOException
     *         If the first byte cannot be read for any reason other than the end of the file,
     *         if the input stream has been closed, or if some other I/O error occurs.
     *
     * @return An Icon instance representing the specified InputStream
     */
    @Nonnull
    public static Icon from(@Nonnull InputStream stream, @Nonnull IconType type) throws IOException {
        Checks.notNull(stream, "InputStream");
        Checks.notNull(type, "IconType");

        ByteBuf buf = IOUtil.readIntoByteBuf(stream, NettyConfig.getGlobalAllocator());
        return from(buf, type);
    }

    /**
     * Creates an {@link Icon Icon} with the specified image data.
     *
     * @param  data
     *         not-null image data bytes.
     * @param  type
     *         The type of image
     *
     * @throws IllegalArgumentException
     *         if the provided data is null
     *
     * @return An Icon instance representing the specified image data
     */
    @Nonnull
    public static Icon from(@Nonnull byte[] data, @Nonnull IconType type) {
        Checks.notNull(data, "Provided byte[]");
        Checks.notNull(type, "IconType");
        String header = type.getHeader();
        int headerLen = header.length();
        int len = data.length;
        int b64Len = ((len + 2) / 3) * 4;
        byte[] combined = new byte[headerLen + b64Len];
        for (int i = 0; i < headerLen; i++) {
            combined[i] = (byte) header.charAt(i);
        }
        encodeBase64(data, len, combined, headerLen);
        return new Icon(new String(combined, StandardCharsets.US_ASCII));
    }

    /**
     * Creates an {@link Icon Icon} from the specified Netty {@link ByteBuf}.
     * This will use {@link Icon.IconType#JPEG} but discord is capable of
     * interpreting other types correctly either way.
     *
     * <p><b>Note:</b> The provided {@link ByteBuf} is automatically released by this method.
     *
     * @param  buffer
     *         not-null image buffer.
     *
     * @throws IllegalArgumentException
     *         if the provided buffer is null
     *
     * @return An Icon instance representing the specified image buffer
     */
    @Nonnull
    public static Icon from(@Nonnull ByteBuf buffer) {
        return from(buffer, IconType.JPEG);
    }

    /**
     * Creates an {@link Icon Icon} from the specified Netty {@link ByteBuf}.
     *
     * <p><b>Note:</b> The provided {@link ByteBuf} is automatically released by this method.
     *
     * @param  buffer
     *         not-null image buffer.
     * @param  type
     *         The type of image
     *
     * @throws IllegalArgumentException
     *         if the provided buffer is null
     *
     * @return An Icon instance representing the specified image buffer
     */
    @Nonnull
    public static Icon from(@Nonnull ByteBuf buffer, @Nonnull IconType type) {
        Checks.notNull(buffer, "ByteBuf");
        Checks.notNull(type, "IconType");
        try {
            int len = buffer.readableBytes();
            String header = type.getHeader();
            int headerLen = header.length();
            int b64Len = ((len + 2) / 3) * 4;
            byte[] combined = new byte[headerLen + b64Len];
            for (int i = 0; i < headerLen; i++) {
                combined[i] = (byte) header.charAt(i);
            }
            if (buffer.hasArray()) {
                encodeBase64Range(
                        buffer.array(), buffer.arrayOffset() + buffer.readerIndex(), len, combined, headerLen);
            } else {
                encodeBase64Buf(buffer, buffer.readerIndex(), len, combined, headerLen);
            }
            return new Icon(new String(combined, StandardCharsets.US_ASCII));
        } finally {
            buffer.release();
        }
    }

    private static void encodeBase64(byte[] src, int len, byte[] dst, int dstOff) {
        encodeBase64Range(src, 0, len, dst, dstOff);
    }

    private static void encodeBase64Range(byte[] src, int srcOff, int len, byte[] dst, int dstOff) {
        int end = srcOff + (len / 3) * 3;
        int si = srcOff;
        int di = dstOff;
        while (si < end) {
            int bits = ((src[si] & 0xFF) << 16) | ((src[si + 1] & 0xFF) << 8) | (src[si + 2] & 0xFF);
            dst[di++] = BASE64_ALPHABET[(bits >>> 18) & 0x3F];
            dst[di++] = BASE64_ALPHABET[(bits >>> 12) & 0x3F];
            dst[di++] = BASE64_ALPHABET[(bits >>> 6) & 0x3F];
            dst[di++] = BASE64_ALPHABET[bits & 0x3F];
            si += 3;
        }
        int rem = (srcOff + len) - si;
        if (rem == 1) {
            int b0 = src[si] & 0xFF;
            dst[di++] = BASE64_ALPHABET[b0 >>> 2];
            dst[di++] = BASE64_ALPHABET[(b0 & 0x03) << 4];
            dst[di++] = '=';
            dst[di] = '=';
        } else if (rem == 2) {
            int b0 = src[si] & 0xFF;
            int b1 = src[si + 1] & 0xFF;
            dst[di++] = BASE64_ALPHABET[b0 >>> 2];
            dst[di++] = BASE64_ALPHABET[((b0 & 0x03) << 4) | (b1 >>> 4)];
            dst[di++] = BASE64_ALPHABET[(b1 & 0x0F) << 2];
            dst[di] = '=';
        }
    }

    private static void encodeBase64Buf(ByteBuf src, int srcOff, int len, byte[] dst, int dstOff) {
        int end = srcOff + (len / 3) * 3;
        int si = srcOff;
        int di = dstOff;
        while (si < end) {
            int bits = ((src.getByte(si) & 0xFF) << 16)
                    | ((src.getByte(si + 1) & 0xFF) << 8)
                    | (src.getByte(si + 2) & 0xFF);
            dst[di++] = BASE64_ALPHABET[(bits >>> 18) & 0x3F];
            dst[di++] = BASE64_ALPHABET[(bits >>> 12) & 0x3F];
            dst[di++] = BASE64_ALPHABET[(bits >>> 6) & 0x3F];
            dst[di++] = BASE64_ALPHABET[bits & 0x3F];
            si += 3;
        }
        int rem = (srcOff + len) - si;
        if (rem == 1) {
            int b0 = src.getByte(si) & 0xFF;
            dst[di++] = BASE64_ALPHABET[b0 >>> 2];
            dst[di++] = BASE64_ALPHABET[(b0 & 0x03) << 4];
            dst[di++] = '=';
            dst[di] = '=';
        } else if (rem == 2) {
            int b0 = src.getByte(si) & 0xFF;
            int b1 = src.getByte(si + 1) & 0xFF;
            dst[di++] = BASE64_ALPHABET[b0 >>> 2];
            dst[di++] = BASE64_ALPHABET[((b0 & 0x03) << 4) | (b1 >>> 4)];
            dst[di++] = BASE64_ALPHABET[(b1 & 0x0F) << 2];
            dst[di] = '=';
        }
    }

    /**
     * The base64 encoded data for this Icon
     *
     * @return String representation of the encoded data for this icon
     */
    @Nonnull
    public String getEncoding() {
        return encoding;
    }

    /**
     * Supported image types for the Discord API.
     */
    public enum IconType {
        /** JPEG */
        JPEG("image/jpeg"),
        /** PNG */
        PNG("image/png"),
        /** WEBP */
        WEBP("image/webp"),
        /** GIF */
        GIF("image/gif"),

        /** Placeholder for unsupported IconTypes */
        UNKNOWN("image/jpeg");

        private static final IconType[] VALUES = values();

        private final String mime;
        private final String header;

        IconType(@Nonnull String mime) {
            this.mime = mime;
            this.header = "data:" + mime + ";base64,";
        }

        /**
         * Resolves the provided MIME Type to the equivalent IconType.
         * <br>If the type is not supported, {@link #UNKNOWN} is returned.
         *
         * @param  mime
         *         The MIME type
         *
         * @return The resolved IconType or {@link #UNKNOWN}.
         */
        @Nonnull
        public static IconType fromMIME(@Nonnull String mime) {
            Checks.notNull(mime, "MIME Type");
            for (IconType type : VALUES) {
                if (type.mime.equalsIgnoreCase(mime)) {
                    return type;
                }
            }
            return UNKNOWN;
        }

        /**
         * Resolves the provided file extension type to the equivalent IconType.
         * <br>If the type is not supported, {@link #UNKNOWN} is returned.
         *
         * @param  extension
         *         The extension type
         *
         * @return The resolved IconType or {@link #UNKNOWN}.
         */
        @Nonnull
        public static IconType fromExtension(@Nonnull String extension) {
            Checks.notNull(extension, "Extension Type");
            return switch (extension.toLowerCase(Locale.ROOT)) {
                case "jpe", "jif", "jfif", "jfi", "jpg", "jpeg" -> JPEG;
                case "png" -> PNG;
                case "webp" -> WEBP;
                case "gif" -> GIF;
                default -> UNKNOWN;
            };
        }

        /**
         * The MIME Type
         *
         * @return The MIME Type
         * @see <a href="https://en.wikipedia.org/wiki/MIME" target="_blank">MIME</a>
         */
        @Nonnull
        public String getMIME() {
            return mime;
        }

        /**
         * The data header for the encoding of an image.
         *
         * @return The data header
         */
        @Nonnull
        public String getHeader() {
            return header;
        }
    }
}
