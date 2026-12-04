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
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * Lazily parsed {@link List} backed by a raw byte/char slice until any element is accessed or mutated.
 */
public final class LazyList extends AbstractList<Object> implements RandomAccess {
    private static final int DEDUP_FLAG = Integer.MIN_VALUE;

    private Object source;
    private LazySliceDecoder decoder;
    private final int offset;
    private final int lengthAndFlag;
    private List<Object> materialized;

    public LazyList(byte[] bytes, int offset, int length, boolean deduplicateStrings, LazySliceDecoder decoder) {
        this.source = bytes;
        this.offset = offset;
        this.lengthAndFlag = length | (deduplicateStrings ? DEDUP_FLAG : 0);
        this.decoder = decoder;
    }

    public LazyList(String str, int offset, int length, boolean deduplicateStrings, LazySliceDecoder decoder) {
        this.source = str;
        this.offset = offset;
        this.lengthAndFlag = length | (deduplicateStrings ? DEDUP_FLAG : 0);
        this.decoder = decoder;
    }

    private List<Object> ensureMaterialized() {
        List<Object> l = materialized;
        if (l == null) {
            Object src = source;
            int len = lengthAndFlag & Integer.MAX_VALUE;
            boolean dedup = (lengthAndFlag & DEDUP_FLAG) != 0;
            l = src instanceof byte[] b
                    ? decoder.decodeArray(b, null, offset, len, dedup)
                    : decoder.decodeArray(null, (String) src, offset, len, dedup);
            materialized = l;
            source = null;
            decoder = null;
        }
        return l;
    }

    public List<Object> materialize() {
        return ensureMaterialized();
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
    public boolean contains(Object o) {
        return ensureMaterialized().contains(o);
    }

    @Override
    public Object get(int index) {
        return ensureMaterialized().get(index);
    }

    @Override
    public Object set(int index, Object element) {
        return ensureMaterialized().set(index, element);
    }

    @Override
    public boolean add(Object element) {
        return ensureMaterialized().add(element);
    }

    @Override
    public void add(int index, Object element) {
        ensureMaterialized().add(index, element);
    }

    @Override
    public Object remove(int index) {
        return ensureMaterialized().remove(index);
    }

    @Override
    public boolean remove(Object o) {
        return ensureMaterialized().remove(o);
    }

    @Override
    public boolean addAll(Collection<?> c) {
        return ensureMaterialized().addAll(c);
    }

    @Override
    public boolean addAll(int index, Collection<?> c) {
        return ensureMaterialized().addAll(index, c);
    }

    @Override
    public boolean containsAll(Collection<?> c) {
        return ensureMaterialized().containsAll(c);
    }

    @Override
    public boolean removeAll(Collection<?> c) {
        return ensureMaterialized().removeAll(c);
    }

    @Override
    public boolean retainAll(Collection<?> c) {
        return ensureMaterialized().retainAll(c);
    }

    @Override
    public void replaceAll(UnaryOperator<Object> operator) {
        ensureMaterialized().replaceAll(operator);
    }

    @Override
    public void sort(Comparator<? super Object> c) {
        ensureMaterialized().sort(c);
    }

    @Override
    public void forEach(Consumer<? super Object> action) {
        ensureMaterialized().forEach(action);
    }

    @Override
    public int indexOf(Object o) {
        return ensureMaterialized().indexOf(o);
    }

    @Override
    public int lastIndexOf(Object o) {
        return ensureMaterialized().lastIndexOf(o);
    }

    @Override
    public void clear() {
        ensureMaterialized().clear();
    }

    @Override
    public List<Object> subList(int fromIndex, int toIndex) {
        return ensureMaterialized().subList(fromIndex, toIndex);
    }

    @Override
    public Object[] toArray() {
        return ensureMaterialized().toArray();
    }

    @Override
    public <T> T[] toArray(T[] a) {
        return ensureMaterialized().toArray(a);
    }

    @Override
    public Iterator<Object> iterator() {
        return ensureMaterialized().iterator();
    }

    @Override
    public ListIterator<Object> listIterator() {
        return ensureMaterialized().listIterator();
    }

    @Override
    public ListIterator<Object> listIterator(int index) {
        return ensureMaterialized().listIterator(index);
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
