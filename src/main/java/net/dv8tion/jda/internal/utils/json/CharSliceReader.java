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

package net.dv8tion.jda.internal.utils.json;

import java.io.Reader;

/**
 * Zero-copy {@link Reader} over a slice of a {@link String} to avoid {@link String#substring(int, int)} copies
 * when Jackson materializes lazy {@link LazyMap}/{@link LazyList} slices.
 */
final class CharSliceReader extends Reader {
    private final String str;
    private int pos;
    private final int end;

    CharSliceReader(String str, int offset, int length) {
        this.str = str;
        this.pos = offset;
        this.end = offset + length;
    }

    @Override
    public int read() {
        return pos < end ? str.charAt(pos++) : -1;
    }

    @Override
    public int read(char[] cbuf, int off, int len) {
        if (pos >= end) {
            return -1;
        }
        int count = Math.min(len, end - pos);
        str.getChars(pos, pos + count, cbuf, off);
        pos += count;
        return count;
    }

    @Override
    public void close() {}
}
