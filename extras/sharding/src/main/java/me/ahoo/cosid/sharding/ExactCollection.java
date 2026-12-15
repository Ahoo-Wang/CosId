/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.cosid.sharding;

import java.util.AbstractCollection;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.RandomAccess;

/**
 * Exact-size collection optimized for known node counts.
 *
 * <p>Used by Interval and Mod algorithms where the number of
 * nodes is known in advance, avoiding the memory overhead
 * of HashSet and unnecessary array expansion.
 *
 * <p>The algorithm fills the slots by index ({@link #add(int, Object)}); through the {@link Collection} interface the
 * collection is read-only. Every mutator ({@code add}, {@code remove}, {@code clear}, the bulk ones and the iterator's
 * {@code remove}) throws {@link UnsupportedOperationException}: the collections returned by {@link Sharding} are often
 * the algorithm's own nodes (its effective nodes, a cached range) and are shared by every caller, so a caller that
 * removed a node would change the routing of every later call.
 *
 * @author ahoo wang
 */
public class ExactCollection<E> extends AbstractCollection<E> implements RandomAccess {

    @SuppressWarnings("rawtypes")
    private static final ExactCollection EMPTY = new ExactCollection(0);

    @SuppressWarnings("unchecked")
    public static <E> ExactCollection<E> empty() {
        return (ExactCollection<E>) EMPTY;
    }

    private final int size;
    private final Object[] elements;

    public ExactCollection(int size) {
        this.size = size;
        this.elements = new Object[size];
    }

    public ExactCollection(Object... elements) {
        this.size = elements.length;
        this.elements = elements;
    }

    @Override
    public int size() {
        return size;
    }

    @SuppressWarnings("unchecked")
    public E get(int index) {
        return (E) elements[index];
    }

    public void add(int index, E element) {
        this.elements[index] = element;
    }

    public int indexOf(Object element) {
        if (element == null) {
            return -1;
        }
        for (int i = 0; i < elements.length; i++) {
            if (element.equals(elements[i])) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public boolean contains(Object o) {
        return indexOf(o) >= 0;
    }

    @Override
    public Iterator<E> iterator() {
        return new Itr();
    }

    @Override
    public Object[] toArray() {
        return Arrays.copyOf(elements, size);
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> T[] toArray(T[] a) {
        if (a.length < size) {
            return (T[]) Arrays.copyOf(elements, size, a.getClass());
        }
        System.arraycopy(elements, 0, a, 0, size);
        if (a.length > size) {
            a[size] = null;
        }
        return a;
    }

    @Override
    public boolean remove(Object o) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean addAll(Collection<? extends E> c) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean removeAll(Collection<?> c) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean retainAll(Collection<?> c) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int hashCode() {
        return new HashSet<>(Arrays.asList(elements)).hashCode();
    }

    @SuppressWarnings("unchecked")
    @Override
    public boolean equals(Object obj) {
        if (!(obj instanceof Collection)) {
            return false;
        }
        Collection<E> other = (Collection<E>) obj;
        if (size != other.size()) {
            return false;
        }

        return new HashSet<>(Arrays.asList(elements)).equals(new HashSet<>(other));
    }

    @Override
    public void clear() {
        throw new UnsupportedOperationException();
    }

    private class Itr implements Iterator<E> {
        int cursor = 0;

        @Override
        public boolean hasNext() {
            return cursor < size;
        }

        @SuppressWarnings("unchecked")
        @Override
        public E next() {
            if (!hasNext()) {
                throw new NoSuchElementException("Cursor: " + cursor + ", Size: " + size);
            }
            E element = (E) elements[cursor];
            cursor++;
            return element;
        }
    }
}
