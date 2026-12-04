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

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Implements an algorithm that can strip or replace markdown in any supplied string.
 *
 * @see #sanitize(String, net.dv8tion.jda.api.utils.MarkdownSanitizer.SanitizationStrategy)
 */
public class MarkdownSanitizer {
    /** Normal characters that are not special for markdown, ignoring this has no effect */
    public static final int NORMAL = 0;
    /** Bold region such as "**Hello**" */
    public static final int BOLD = 1 << 0;
    /** Italics region for underline such as "_Hello_" */
    public static final int ITALICS_U = 1 << 1;
    /** Italics region for asterisks such as "*Hello*" */
    public static final int ITALICS_A = 1 << 2;
    /** Monospace region such as "`Hello`" */
    public static final int MONO = 1 << 3;
    /** Monospace region such as "``Hello``" */
    public static final int MONO_TWO = 1 << 4;
    /** Codeblock region such as "```Hello```" */
    public static final int BLOCK = 1 << 5;
    /** Spoiler region such as "||Hello||" */
    public static final int SPOILER = 1 << 6;
    /** Underline region such as "__Hello__" */
    public static final int UNDERLINE = 1 << 7;
    /** Strikethrough region such as "~~Hello~~" */
    public static final int STRIKE = 1 << 8;
    /** Quote region such as {@code "> text here"} */
    public static final int QUOTE = 1 << 9;
    /** Quote block region such as {@code ">>> text here"} */
    public static final int QUOTE_BLOCK = 1 << 10;

    private static final int ESCAPED_BOLD = Integer.MIN_VALUE | BOLD;
    private static final int ESCAPED_ITALICS_U = Integer.MIN_VALUE | ITALICS_U;
    private static final int ESCAPED_ITALICS_A = Integer.MIN_VALUE | ITALICS_A;
    private static final int ESCAPED_MONO = Integer.MIN_VALUE | MONO;
    private static final int ESCAPED_MONO_TWO = Integer.MIN_VALUE | MONO_TWO;
    private static final int ESCAPED_BLOCK = Integer.MIN_VALUE | BLOCK;
    private static final int ESCAPED_SPOILER = Integer.MIN_VALUE | SPOILER;
    private static final int ESCAPED_UNDERLINE = Integer.MIN_VALUE | UNDERLINE;
    private static final int ESCAPED_STRIKE = Integer.MIN_VALUE | STRIKE;
    private static final int ESCAPED_QUOTE = Integer.MIN_VALUE | QUOTE;

    private int ignored;
    private SanitizationStrategy strategy;

    public MarkdownSanitizer() {
        this.ignored = NORMAL;
        this.strategy = SanitizationStrategy.REMOVE;
    }

    public MarkdownSanitizer(int ignored, @Nullable SanitizationStrategy strategy) {
        this.ignored = ignored;
        this.strategy = strategy == null ? SanitizationStrategy.REMOVE : strategy;
    }

    /**
     * Sanitize string with default settings.
     * <br>Same as {@code sanitize(sequence, SanitizationStrategy.REMOVE)}
     *
     * @param  sequence
     *         The string to sanitize
     *
     * @return The sanitized string
     */
    @Nonnull
    public static String sanitize(@Nonnull String sequence) {
        return sanitize(sequence, SanitizationStrategy.REMOVE);
    }

    /**
     * Sanitize string without ignoring anything.
     *
     * @param  sequence
     *         The string to sanitize
     * @param  strategy
     *         The {@link MarkdownSanitizer.SanitizationStrategy} to apply
     *
     * @throws IllegalArgumentException
     *         If provided with null
     *
     * @return The sanitized string
     *
     * @see    MarkdownSanitizer#MarkdownSanitizer()
     * @see    #withIgnored(int)
     */
    @Nonnull
    public static String sanitize(@Nonnull String sequence, @Nonnull SanitizationStrategy strategy) {
        Checks.notNull(sequence, "String");
        Checks.notNull(strategy, "Strategy");
        return new MarkdownSanitizer().withStrategy(strategy).compute(sequence);
    }

    /**
     * Escapes every markdown formatting found in the provided string.
     *
     * @param  sequence
     *         The string to sanitize
     *
     * @throws IllegalArgumentException
     *         If provided with null
     *
     * @return The string with escaped markdown
     *
     * @see    #escape(String, int)
     */
    @Nonnull
    public static String escape(@Nonnull String sequence) {
        return escape(sequence, NORMAL);
    }

    /**
     * Escapes every markdown formatting found in the provided string.
     * <br>Example: {@code escape("**Hello** ~~World~~!", MarkdownSanitizer.BOLD | MarkdownSanitizer.STRIKE)}
     *
     * @param  sequence
     *         The string to sanitize
     * @param  ignored
     *         Formats to ignore
     *
     * @throws IllegalArgumentException
     *         If provided with null
     *
     * @return The string with escaped markdown
     */
    @Nonnull
    public static String escape(@Nonnull String sequence, int ignored) {
        return new MarkdownSanitizer()
                .withIgnored(ignored)
                .withStrategy(SanitizationStrategy.ESCAPE)
                .compute(sequence);
    }

    /**
     * Escapes every single markdown formatting token found in the provided string.
     * <br>Example: {@code escape("**Hello _World_", true)}
     *
     * @param sequence
     *        The string to sanitize
     * @param single
     *        Whether it should scape single tokens or not.
     *
     * @throws IllegalArgumentException
     *         If provided with null sequence
     *
     * @return The string with escaped markdown
     */
    @Nonnull
    public static String escape(@Nonnull String sequence, boolean single) {
        Checks.notNull(sequence, "Input");
        if (!single) {
            return escape(sequence);
        }

        StringBuilder builder = new StringBuilder();
        boolean escaped = false;
        boolean newline = true;
        for (int i = 0; i < sequence.length(); i++) {
            char current = sequence.charAt(i);
            if (newline) {
                newline = Character.isWhitespace(current); // might still be a quote if prefixed by whitespace
                if (current == '>') {
                    // Check for quote if line starts with angle bracket
                    if (i + 1 < sequence.length() && Character.isWhitespace(sequence.charAt(i + 1))) {
                        builder.append("\\>"); // simple quote
                    } else if (i + 3 < sequence.length()
                            && sequence.startsWith(">>>", i)
                            && Character.isWhitespace(sequence.charAt(i + 3))) {
                        builder.append("\\>\\>\\>").append(sequence.charAt(i + 3)); // block quote
                        i += 3; // since we include 3 angle brackets AND whitespace
                    } else {
                        builder.append(current); // just a normal angle bracket
                    }
                    continue;
                }
            }

            if (escaped) {
                builder.append(current);
                escaped = false;
                continue;
            }
            // Handle average case
            switch (current) {
                case '*': // simple markdown escapes for single characters
                case '_':
                case '`':
                    builder.append('\\').append(current);
                    break;
                case '|': // cases that require at least 2 characters in sequence
                case '~':
                    if (i + 1 < sequence.length() && sequence.charAt(i + 1) == current) {
                        builder.append('\\').append(current).append('\\').append(current);
                        i++;
                    } else {
                        builder.append(current);
                    }
                    break;
                case '\\': // escape character
                    builder.append(current);
                    escaped = true;
                    break;
                case '\n': // linefeed is a special case for quotes
                    builder.append(current);
                    newline = true;
                    break;
                default:
                    builder.append(current);
            }
        }
        return builder.toString();
    }

    /**
     * Switches the used {@link MarkdownSanitizer.SanitizationStrategy}.
     *
     * @param  strategy
     *         The new strategy
     *
     * @throws IllegalArgumentException
     *         If provided with null
     *
     * @return The current sanitizer instance with the new strategy
     */
    @Nonnull
    public MarkdownSanitizer withStrategy(@Nonnull SanitizationStrategy strategy) {
        Checks.notNull(strategy, "Strategy");
        this.strategy = strategy;
        return this;
    }

    /**
     * Specific regions to ignore.
     * <br>Example: {@code new MarkdownSanitizer().withIgnored(MarkdownSanitizer.BOLD | MarkdownSanitizer.UNDERLINE).compute("Hello __world__!")}
     *
     * @param  ignored
     *         The regions to ignore
     *
     * @return The current sanitizer instance with the new ignored regions
     */
    @Nonnull
    public MarkdownSanitizer withIgnored(int ignored) {
        this.ignored |= ignored;
        return this;
    }

    private static boolean isWordChars(String seq, int end) {
        for (int i = 0; i < end; i++) {
            char ch = seq.charAt(i);
            boolean isWord =
                    (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '_';
            if (!isWord) {
                return false;
            }
        }
        return true;
    }

    private boolean hasCollision(int index, @Nonnull String sequence, char c) {
        if (index < 0) {
            return false;
        }
        return index < sequence.length() - 1 && sequence.charAt(index + 1) == c;
    }

    private int findEndIndex(int afterIndex, int region, @Nonnull String sequence) {
        if (isEscape(region)) {
            return -1;
        }
        int lastMatch = afterIndex + getDelta(region) + 1;
        while (lastMatch != -1) {
            switch (region) {
                case BOLD | ITALICS_A:
                    lastMatch = sequence.indexOf("***", lastMatch);
                    break;
                case BOLD:
                    lastMatch = sequence.indexOf("**", lastMatch);
                    if (lastMatch != -1
                            && hasCollision(lastMatch + 1, sequence, '*')) // did we find a bold italics tag?
                    {
                        lastMatch += 3;
                        continue;
                    }
                    break;
                case ITALICS_A:
                    lastMatch = sequence.indexOf('*', lastMatch);
                    if (lastMatch != -1 && hasCollision(lastMatch, sequence, '*')) // did we find a bold tag?
                    {
                        if (hasCollision(lastMatch + 1, sequence, '*')) {
                            lastMatch += 3;
                        } else {
                            lastMatch += 2;
                        }
                        continue;
                    }
                    break;
                case UNDERLINE:
                    lastMatch = sequence.indexOf("__", lastMatch);
                    break;
                case ITALICS_U:
                    lastMatch = sequence.indexOf('_', lastMatch);
                    if (lastMatch != -1 && hasCollision(lastMatch, sequence, '_')) // did we find an underline tag?
                    {
                        lastMatch += 2;
                        continue;
                    }
                    break;
                case SPOILER:
                    lastMatch = sequence.indexOf("||", lastMatch);
                    break;
                case BLOCK:
                    lastMatch = sequence.indexOf("```", lastMatch);
                    break;
                case MONO_TWO:
                    lastMatch = sequence.indexOf("``", lastMatch);
                    if (lastMatch != -1 && hasCollision(lastMatch + 1, sequence, '`')) // did we find a codeblock?
                    {
                        lastMatch += 3;
                        continue;
                    }
                    break;
                case MONO:
                    lastMatch = sequence.indexOf('`', lastMatch);
                    if (lastMatch != -1 && hasCollision(lastMatch, sequence, '`')) // did we find a codeblock?
                    {
                        if (hasCollision(lastMatch + 1, sequence, '`')) {
                            lastMatch += 3;
                        } else {
                            lastMatch += 2;
                        }
                        continue;
                    }
                    break;
                case STRIKE:
                    lastMatch = sequence.indexOf("~~", lastMatch);
                    break;
                default:
                    return -1;
            }
            if (lastMatch == -1 || !doesEscape(lastMatch, sequence)) {
                return lastMatch;
            }
            lastMatch++;
        }
        return -1;
    }

    private static boolean matchesQuoteAt(String sequence, int start) {
        int len = sequence.length();
        return start + 1 < len && sequence.charAt(start) == '>' && sequence.charAt(start + 1) == ' ';
    }

    private int getDelta(int region) {
        switch (region) {
            case ESCAPED_BLOCK:
            case ESCAPED_BOLD | ITALICS_A:
            case BLOCK:
            case BOLD | ITALICS_A:
                return 3;
            case ESCAPED_MONO_TWO:
            case ESCAPED_BOLD:
            case ESCAPED_UNDERLINE:
            case ESCAPED_SPOILER:
            case ESCAPED_STRIKE:
            case MONO_TWO:
            case BOLD:
            case UNDERLINE:
            case SPOILER:
            case STRIKE:
                return 2;
            case ESCAPED_ITALICS_A:
            case ESCAPED_ITALICS_U:
            case ESCAPED_MONO:
            case ESCAPED_QUOTE:
            case ITALICS_A:
            case ITALICS_U:
            case MONO:
                return 1;
            default:
                return 0;
        }
    }

    private static boolean isRegexWhitespace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == 0x0B;
    }

    private static boolean matchesQuoteBlockAt(String sequence, int start) {
        int len = sequence.length();
        if (start + 4 >= len
                || sequence.charAt(start) != '>'
                || sequence.charAt(start + 1) != '>'
                || sequence.charAt(start + 2) != '>') {
            return false;
        }
        int p = start + 3;
        if (!isRegexWhitespace(sequence.charAt(p))) {
            return false;
        }
        while (p < len && isRegexWhitespace(sequence.charAt(p))) {
            p++;
        }
        return p < len;
    }

    private boolean doesEscape(int index, @Nonnull String seq) {
        int backslashes = 0;
        for (int i = index - 1; i > -1; i--) {
            if (seq.charAt(i) != '\\') {
                break;
            }
            backslashes++;
        }
        return backslashes % 2 != 0;
    }

    private boolean isEscape(int region) {
        return (Integer.MIN_VALUE & region) != 0;
    }

    private boolean isIgnored(int nextRegion) {
        return (nextRegion & ignored) == nextRegion;
    }

    private int getRegion(int index, @Nonnull String sequence) {
        int len = sequence.length();
        char current = sequence.charAt(index);
        switch (current) {
            case '*':
                if (len - index >= 3 && sequence.charAt(index + 1) == '*' && sequence.charAt(index + 2) == '*') {
                    return doesEscape(index, sequence) ? ESCAPED_BOLD | ITALICS_A : BOLD | ITALICS_A;
                }
                if (len - index >= 2 && sequence.charAt(index + 1) == '*') {
                    return doesEscape(index, sequence) ? ESCAPED_BOLD : BOLD;
                }
                return doesEscape(index, sequence) ? ESCAPED_ITALICS_A : ITALICS_A;
            case '_':
                if (len - index >= 2 && sequence.charAt(index + 1) == '_') {
                    return doesEscape(index, sequence) ? ESCAPED_UNDERLINE : UNDERLINE;
                }
                return doesEscape(index, sequence) ? ESCAPED_ITALICS_U : ITALICS_U;
            case '`':
                if (len - index >= 3 && sequence.charAt(index + 1) == '`' && sequence.charAt(index + 2) == '`') {
                    return doesEscape(index, sequence) ? ESCAPED_BLOCK : BLOCK;
                }
                if (len - index >= 2 && sequence.charAt(index + 1) == '`') {
                    return doesEscape(index, sequence) ? ESCAPED_MONO_TWO : MONO_TWO;
                }
                return doesEscape(index, sequence) ? ESCAPED_MONO : MONO;
            case '~':
                if (len - index >= 2 && sequence.charAt(index + 1) == '~') {
                    return doesEscape(index, sequence) ? ESCAPED_STRIKE : STRIKE;
                }
                return NORMAL;
            case '|':
                if (len - index >= 2 && sequence.charAt(index + 1) == '|') {
                    return doesEscape(index, sequence) ? ESCAPED_SPOILER : SPOILER;
                }
                return NORMAL;
            default:
                return NORMAL;
        }
    }

    @Nonnull
    private String handleRegion(int start, int end, @Nonnull String sequence, int region) {
        String resolved = sequence.substring(start, end);
        switch (region) {
            case BLOCK:
            case MONO:
            case MONO_TWO:
                return resolved;
            default:
                return compute(resolved);
        }
    }

    private void applyStrategy(int region, @Nonnull String seq, @Nonnull StringBuilder builder) {
        if (strategy == SanitizationStrategy.REMOVE) {
            if (region == BLOCK) {
                int nl = seq.indexOf('\n');
                if (nl > 0 && isWordChars(seq, nl)) {
                    builder.append(seq, nl + 1, seq.length());
                    return;
                }
            }
            builder.append(seq);
            return;
        }
        if (region == UNDERLINE) {
            builder.append("\\_\\_").append(seq).append("\\_\\_");
            return;
        } else if (region == BOLD) {
            builder.append("\\*\\*").append(seq).append("\\*\\*");
            return;
        } else if (region == (BOLD | ITALICS_A)) {
            builder.append("\\*\\*\\*").append(seq).append("\\*\\*\\*");
            return;
        }
        String token = switch (region) {
            case NORMAL -> "";
            case ITALICS_U -> "_";
            case ITALICS_A -> "*";
            case MONO -> "`";
            case MONO_TWO -> "``";
            case BLOCK -> "```";
            case SPOILER -> "||";
            case STRIKE -> "~~";
            default ->
                throw new IllegalStateException(
                        "Found illegal region for strategy ESCAPE '" + region + "' with no known format token!");
        };
        builder.append('\\').append(token).append(seq).append('\\').append(token);
    }

    /**
     * Computes the provided input.
     * <br>Uses the specified {@link MarkdownSanitizer.SanitizationStrategy} and
     * ignores any regions specified with {@link #withIgnored(int)}.
     *
     * @param  sequence
     *         The string to compute
     *
     * @throws IllegalArgumentException
     *         If the provided string is null
     *
     * @return The resulting string after applying the computation
     */
    @Nonnull
    public String compute(@Nonnull String sequence) {
        Checks.notNull(sequence, "Input");
        String end = handleQuote(sequence, 0);
        if (end != null) {
            return end;
        }

        int len = sequence.length();
        StringBuilder builder = null;
        boolean onlySpacesSinceNewLine = true;
        for (int i = 0; i < len; ) {
            int nextRegion = getRegion(i, sequence);
            char c = sequence.charAt(i);
            boolean isNewLine = c == '\n';
            boolean isSpace = c == ' ';
            onlySpacesSinceNewLine = isNewLine || (onlySpacesSinceNewLine && isSpace);

            if (nextRegion == NORMAL) {
                if (builder != null) {
                    builder.append(c);
                }
                i++;
                if ((isNewLine || (isSpace && onlySpacesSinceNewLine)) && i < len && sequence.charAt(i) == '>') {
                    String result = handleQuote(sequence, i);
                    if (result != null) {
                        if (builder == null) {
                            builder = new StringBuilder(i + result.length());
                            builder.append(sequence, 0, i);
                        }
                        return builder.append(result).toString();
                    }
                }
                continue;
            }

            if (isIgnored(nextRegion)) {
                int delta = getDelta(nextRegion);
                if (builder != null) {
                    builder.append(sequence, i, i + delta);
                }
                i += delta;
                continue;
            }
            int endRegion = findEndIndex(i, nextRegion, sequence);
            int delta = getDelta(nextRegion);
            if (endRegion == -1) {
                if (builder != null) {
                    builder.append(sequence, i, i + delta);
                }
                i += delta;
                continue;
            }
            if (builder == null) {
                builder = new StringBuilder(len);
                if (i > 0) {
                    builder.append(sequence, 0, i);
                }
            }
            applyStrategy(nextRegion, handleRegion(i + delta, endRegion, sequence, nextRegion), builder);
            i = endRegion + delta;
        }
        return builder == null ? sequence : builder.toString();
    }

    private String handleQuote(@Nonnull String sequence, int offset) {
        // Special handling for quote
        if (!isIgnored(QUOTE) && matchesQuoteAt(sequence, offset)) {
            int start = offset + 2;
            String inner = compute(sequence.substring(start));
            if (strategy == SanitizationStrategy.ESCAPE) {
                return "\\> " + inner;
            }
            return inner;

        } else if (!isIgnored(QUOTE_BLOCK) && matchesQuoteBlockAt(sequence, offset)) {
            if (strategy == SanitizationStrategy.ESCAPE) {
                return compute("\\".concat(offset == 0 ? sequence : sequence.substring(offset)));
            }
            return compute(sequence.substring(offset + 4));
        }
        return null;
    }

    public enum SanitizationStrategy {
        /**
         * Remove any format tokens that are not escaped or within a special region.
         * <br>{@code "**Hello** World!" -> "Hello World!"}
         */
        REMOVE,

        /**
         * Escape any format tokens that are not escaped or within a special region.
         * <br>{@code "**Hello** World!" -> "\**Hello\** World!"}
         */
        ESCAPE,
    }
}
