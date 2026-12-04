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

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.dv8tion.jda.annotations.UnknownNullability;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.internal.utils.Checks;
import net.dv8tion.jda.internal.utils.Helpers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Formatter;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import javax.annotation.Nonnull;

/**
 * Utility methods for various aspects of the API.
 */
public class MiscUtil {
    /**
     * Returns the shard id the given guild will be loaded on for the given amount of shards.
     *
     * <p>Discord determines which guilds a shard is connect to using the following format:
     * {@code shardId == (guildId >>> 22) % totalShards}
     * <br>Source for formula: <a href="https://discord.com/developers/docs/topics/gateway#sharding">Discord Documentation</a>
     *
     * @param guildId
     *        The guild id.
     * @param shards
     *        The amount of shards.
     *
     * @return The shard id for the guild.
     */
    public static int getShardForGuild(long guildId, int shards) {
        return (int) ((guildId >>> 22) % shards);
    }

    /**
     * Returns the shard id the given guild will be loaded on for the given amount of shards.
     *
     * <p>Discord determines which guilds a shard is connect to using the following format:
     * {@code shardId == (guildId >>> 22) % totalShards}
     * <br>Source for formula: <a href="https://discord.com/developers/docs/topics/gateway#sharding">Discord Documentation</a>
     *
     * @param guildId
     *        The guild id.
     * @param shards
     *        The amount of shards.
     *
     * @return The shard id for the guild.
     */
    public static int getShardForGuild(@Nonnull String guildId, int shards) {
        return getShardForGuild(parseSnowflake(guildId), shards);
    }

    /**
     * Returns the shard id the given {@link Guild} will be loaded on for the given amount of shards.
     *
     * <p>Discord determines which guilds a shard is connect to using the following format:
     * {@code shardId == (guildId >>> 22) % totalShards}
     * <br>Source for formula: <a href="https://discord.com/developers/docs/topics/gateway#sharding">Discord Documentation</a>
     *
     * @param guild
     *        The guild.
     * @param shards
     *        The amount of shards.
     *
     * @return The shard id for the guild.
     */
    public static int getShardForGuild(@Nonnull Guild guild, int shards) {
        return getShardForGuild(guild.getIdLong(), shards);
    }

    /**
     * Generates a new thread-safe {@link Long2ObjectMap}
     *
     * @param  <T>
     *         The Object type
     *
     * @return a new thread-safe {@link Long2ObjectMap}
     */
    @Nonnull
    public static <T> Long2ObjectMap<T> newLongMap() {
        return Long2ObjectMaps.synchronize(new Long2ObjectOpenHashMap<>());
    }

    @Nonnull
    public static <T> Long2ObjectMap<T> newLongMap(int initialCapacity) {
        return Long2ObjectMaps.synchronize(new Long2ObjectOpenHashMap<>(initialCapacity));
    }

    /**
     * Parses a decimal unsigned 64-bit long using a single-pass ASCII fast path for
     * 1 to 19 digit values (covering all Discord snowflakes without falling back to
     * {@link Long#parseUnsignedLong(String)}'s slower multi-pass path).
     *
     * @param input The decimal string to parse
     * @return The parsed unsigned long value
     * @throws NumberFormatException If the string cannot be parsed as an unsigned long
     */
    public static long parseUnsignedLong(@Nonnull String input) {
        int len = input.length();
        if (len > 0 && len <= 19) {
            long acc = 0L;
            for (int i = 0; i < len; i++) {
                int d = input.charAt(i) - '0';
                if ((d | (9 - d)) < 0) {
                    return Long.parseUnsignedLong(input);
                }
                acc = acc * 10L + d;
            }
            return acc;
        }
        return Long.parseUnsignedLong(input);
    }

    public static long parseLong(@Nonnull String input) {
        if (input.startsWith("-")) {
            return Long.parseLong(input);
        } else {
            return parseUnsignedLong(input);
        }
    }

    public static long parseSnowflake(@Nonnull String input) {
        Checks.notEmpty(input, "ID");
        try {
            return parseLong(input);
        } catch (NumberFormatException ex) {
            throw new NumberFormatException(Helpers.format(
                    "The specified ID is not a valid snowflake (%s). Expecting a valid long value!", input));
        }
    }

    @UnknownNullability
    public static <E> E locked(@Nonnull ReentrantLock lock, @Nonnull Supplier<E> task) {
        tryLock(lock);
        try {
            return task.get();
        } finally {
            lock.unlock();
        }
    }

    public static void locked(@Nonnull ReentrantLock lock, @Nonnull Runnable task) {
        tryLock(lock);
        try {
            task.run();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Tries to acquire the provided lock in a 10 second timeframe.
     *
     * @param  lock
     *         The lock to acquire
     *
     * @throws IllegalStateException
     *         If the lock could not be acquired
     */
    public static void tryLock(@Nonnull Lock lock) {
        try {
            if (!lock.tryLock() && !lock.tryLock(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Could not acquire lock in a reasonable timeframe! (10 seconds)");
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException("Unable to acquire lock while thread is interrupted!");
        }
    }

    /**
     * Can be used to append a String to a formatter.
     *
     * @param formatter
     *        The {@link Formatter}
     * @param width
     *        Minimum width to meet, filled with space if needed
     * @param precision
     *        Maximum amount of characters to append
     * @param leftJustified
     *        Whether or not to left-justify the value
     * @param out
     *        The String to append
     */
    public static void appendTo(
            @Nonnull Formatter formatter, int width, int precision, boolean leftJustified, @Nonnull String out) {
        try {
            Appendable appendable = formatter.out();
            if (precision > -1 && out.length() > precision) {
                appendable.append(Helpers.truncate(out, precision));
                return;
            }

            if (leftJustified) {
                appendable.append(Helpers.rightPad(out, width));
            } else {
                appendable.append(Helpers.leftPad(out, width));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
