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

package net.dv8tion.jda.api.utils;

import net.dv8tion.jda.internal.utils.Checks;

import java.util.Locale;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Represents a media type (MIME type) for HTTP requests and attachments.
 */
public enum MediaType {
    JSON("application/json; charset=utf-8"),
    TEXT_PLAIN("text/plain; charset=utf-8"),
    OCTET("application/octet-stream"),
    PNG("image/png"),
    GIF("image/gif"),
    JPEG("image/jpeg"),
    WEBP("image/webp"),
    AUDIO_OGG("audio/ogg"),
    FORM("multipart/form-data"),
    MIXED("multipart/mixed"),
    ALTERNATIVE("multipart/alternative"),
    DIGEST("multipart/digest"),
    PARALLEL("multipart/parallel");

    private static final MediaType[] VALUES = values();

    private final String value;
    private final String baseMime;
    private final String type;
    private final String subtype;

    MediaType(@Nonnull String value) {
        this.value = value;
        String raw = extractBase(value);
        this.baseMime = raw;
        int slash = raw.indexOf('/');
        if (slash >= 0) {
            this.type = raw.substring(0, slash);
            this.subtype = raw.substring(slash + 1);
        } else {
            this.type = raw;
            this.subtype = "";
        }
    }

    private static String extractBase(String value) {
        int end = value.indexOf(';');
        if (end < 0) {
            end = value.length();
        }
        int start = 0;
        while (start < end && value.charAt(start) <= ' ') {
            start++;
        }
        while (end > start && value.charAt(end - 1) <= ' ') {
            end--;
        }
        return value.substring(start, end).toLowerCase(Locale.ROOT);
    }

    @Nullable
    public static MediaType parse(@Nullable String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        int end = value.indexOf(';');
        if (end < 0) {
            end = value.length();
        }
        int start = 0;
        while (start < end && value.charAt(start) <= ' ') {
            start++;
        }
        while (end > start && value.charAt(end - 1) <= ' ') {
            end--;
        }
        int len = end - start;
        for (MediaType mediaType : VALUES) {
            String base = mediaType.baseMime;
            if (base.length() == len && equalsAsciiIgnoreCase(value, start, base, len)) {
                return mediaType;
            }
        }
        return OCTET;
    }

    private static boolean equalsAsciiIgnoreCase(String value, int start, String lowerAscii, int len) {
        for (int i = 0; i < len; i++) {
            char c1 = value.charAt(start + i);
            char c2 = lowerAscii.charAt(i);
            if (c1 != c2 && !(c2 >= 'a' && c2 <= 'z' && (c1 | 0x20) == c2)) {
                return false;
            }
        }
        return true;
    }

    @Nonnull
    public static MediaType fromExtension(@Nonnull String extension) {
        Checks.notNull(extension, "Extension");
        switch (extension.toLowerCase(Locale.ROOT)) {
            case "png":
            case "apng":
                return PNG;
            case "gif":
                return GIF;
            case "jpg":
            case "jpeg":
                return JPEG;
            case "webp":
                return WEBP;
            case "json":
                return JSON;
            case "txt":
                return TEXT_PLAIN;
            case "ogg":
            case "oga":
                return AUDIO_OGG;
            default:
                return OCTET;
        }
    }

    @Nonnull
    public String type() {
        return type;
    }

    @Nonnull
    public String subtype() {
        return subtype;
    }

    @Nonnull
    public String getValue() {
        return value;
    }

    @Override
    public String toString() {
        return value;
    }
}
