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

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Represents the embedded resource type.
 * <br>These are typically either Images, Videos or Links.
 */
public enum EmbedType {
    IMAGE,
    VIDEO,
    GIFV,
    ARTICLE,
    LINK,
    RICH,
    AUTO_MODERATION,
    POLL_RESULT,
    UNKNOWN;

    /**
     * Attempts to find the EmbedType from the provided key.
     * <br>If the provided key doesn't match any known {@link net.dv8tion.jda.api.entities.EmbedType EmbedType},
     * this will return {@link net.dv8tion.jda.api.entities.EmbedType#UNKNOWN UNKNOWN}.
     *
     * @param  key
     *         The key related to the {@link net.dv8tion.jda.api.entities.EmbedType EmbedType}.
     *
     * @return The {@link net.dv8tion.jda.api.entities.EmbedType EmbedType} matching the provided key,
     *         or {@link net.dv8tion.jda.api.entities.EmbedType#UNKNOWN UNKNOWN}.
     */
    @Nonnull
    public static EmbedType fromKey(@Nullable String key) {
        if (key == null) {
            return UNKNOWN;
        }
        return switch (key) {
            case "image" -> IMAGE;
            case "video" -> VIDEO;
            case "gifv" -> GIFV;
            case "article" -> ARTICLE;
            case "link" -> LINK;
            case "rich" -> RICH;
            case "auto_moderation_message" -> AUTO_MODERATION;
            case "poll_result" -> POLL_RESULT;
            default -> UNKNOWN;
        };
    }
}
