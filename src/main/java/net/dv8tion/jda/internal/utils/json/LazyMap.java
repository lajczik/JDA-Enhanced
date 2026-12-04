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

import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Lazily parsed {@link Map} backed by a raw byte/char slice until any entry is accessed or mutated.
 */
public final class LazyMap extends AbstractMap<String, Object> {
    private static final int DEDUP_FLAG = Integer.MIN_VALUE;

    private Object source;
    private LazySliceDecoder decoder;
    private final int offset;
    private final int lengthAndFlag;
    private Map<String, Object> materialized;

    public LazyMap(byte[] bytes, int offset, int length, boolean deduplicateStrings, LazySliceDecoder decoder) {
        this.source = bytes;
        this.offset = offset;
        this.lengthAndFlag = length | (deduplicateStrings ? DEDUP_FLAG : 0);
        this.decoder = decoder;
    }

    public LazyMap(String str, int offset, int length, boolean deduplicateStrings, LazySliceDecoder decoder) {
        this.source = str;
        this.offset = offset;
        this.lengthAndFlag = length | (deduplicateStrings ? DEDUP_FLAG : 0);
        this.decoder = decoder;
    }

    private Map<String, Object> ensureMaterialized() {
        Map<String, Object> m = materialized;
        if (m == null) {
            Object src = source;
            int len = lengthAndFlag & Integer.MAX_VALUE;
            boolean dedup = (lengthAndFlag & DEDUP_FLAG) != 0;
            m = src instanceof byte[] b
                    ? decoder.decodeObject(b, null, offset, len, dedup)
                    : decoder.decodeObject(null, (String) src, offset, len, dedup);
            materialized = m;
            source = null;
            decoder = null;
        }
        return m;
    }

    boolean isRawJsonBytes() {
        return materialized == null && source instanceof byte[] && decoder != null && decoder.isRawJson();
    }

    boolean isRawJsonString() {
        return materialized == null && source instanceof String && decoder != null && decoder.isRawJson();
    }

    byte[] rawBytes() {
        return (byte[]) source;
    }

    String rawString() {
        return (String) source;
    }

    int rawOffset() {
        return offset;
    }

    int rawLength() {
        return lengthAndFlag & Integer.MAX_VALUE;
    }

    @Override
    public int size() {
        return ensureMaterialized().size();
    }

    @Override
    public boolean isEmpty() {
        return ensureMaterialized().isEmpty();
    }

    @Override
    public boolean containsKey(Object key) {
        return ensureMaterialized().containsKey(key);
    }

    @Override
    public boolean containsValue(Object value) {
        return ensureMaterialized().containsValue(value);
    }

    @Override
    public Object get(Object key) {
        return ensureMaterialized().get(key);
    }

    @Override
    public Object getOrDefault(Object key, Object defaultValue) {
        return ensureMaterialized().getOrDefault(key, defaultValue);
    }

    @Override
    public Object put(String key, Object value) {
        return ensureMaterialized().put(key, value);
    }

    @Override
    public Object putIfAbsent(String key, Object value) {
        return ensureMaterialized().putIfAbsent(key, value);
    }

    @Override
    public Object remove(Object key) {
        return ensureMaterialized().remove(key);
    }

    @Override
    public boolean remove(Object key, Object value) {
        return ensureMaterialized().remove(key, value);
    }

    @Override
    public boolean replace(String key, Object oldValue, Object newValue) {
        return ensureMaterialized().replace(key, oldValue, newValue);
    }

    @Override
    public Object replace(String key, Object value) {
        return ensureMaterialized().replace(key, value);
    }

    @Override
    public Object computeIfAbsent(String key, Function<? super String, ?> mappingFunction) {
        return ensureMaterialized().computeIfAbsent(key, mappingFunction);
    }

    @Override
    public Object computeIfPresent(String key, BiFunction<? super String, ? super Object, ?> remappingFunction) {
        return ensureMaterialized().computeIfPresent(key, remappingFunction);
    }

    @Override
    public Object compute(String key, BiFunction<? super String, ? super Object, ?> remappingFunction) {
        return ensureMaterialized().compute(key, remappingFunction);
    }

    @Override
    public Object merge(String key, Object value, BiFunction<? super Object, ? super Object, ?> remappingFunction) {
        return ensureMaterialized().merge(key, value, remappingFunction);
    }

    @Override
    public void forEach(BiConsumer<? super String, ? super Object> action) {
        ensureMaterialized().forEach(action);
    }

    @Override
    public void putAll(Map<? extends String, ?> m) {
        ensureMaterialized().putAll(m);
    }

    @Override
    public void clear() {
        ensureMaterialized().clear();
    }

    @Override
    public Set<String> keySet() {
        return ensureMaterialized().keySet();
    }

    @Override
    public Collection<Object> values() {
        return ensureMaterialized().values();
    }

    @Override
    public Set<Entry<String, Object>> entrySet() {
        return ensureMaterialized().entrySet();
    }

    @Override
    public boolean equals(Object o) {
        if (o == this) {
            return true;
        }
        return ensureMaterialized().equals(o);
    }

    @Override
    public int hashCode() {
        return ensureMaterialized().hashCode();
    }
}
