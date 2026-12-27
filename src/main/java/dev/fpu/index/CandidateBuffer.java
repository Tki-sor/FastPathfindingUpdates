package dev.fpu.index;

import java.util.Arrays;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * Ordered snapshot for one query. Each nested query has its own lease.
 * Close on the owner thread after the caller has finished iterating.
 */
public final class CandidateBuffer<T> implements Iterable<T>, AutoCloseable {
    private final NavigationIndex<T> index;
    @SuppressWarnings("unchecked")
    private Entry<T>[] rows = (Entry<T>[]) new Entry<?>[16];
    private int size;
    private long lease;
    private boolean open;
    CandidateBuffer<T> nextFree;
    long collectNanos, sortNanos;

    CandidateBuffer(NavigationIndex<T> index) {
        this.index = index;
    }

    void open() {
        ++lease;
        open = true;
        nextFree = null;
        collectNanos = sortNanos = 0;
    }

    void append(Entry<T> row) {
        if (size == rows.length) rows = Arrays.copyOf(rows, size * 2);
        rows[size++] = row;
    }

    void sort() {
        if (size > 1) Arrays.sort(rows, 0, size);
    }

    public long collectNanos() { return collectNanos; }
    public long sortNanos() { return sortNanos; }
    public int size() { return size; }

    public T get(int position) {
        if (position < 0 || position >= size) throw new IndexOutOfBoundsException(position);
        return rows[position].member;
    }

    /** Identity comparison, also when two members currently use the same navigation. */
    public int indexOf(T member) {
        for (int i = 0; i < size; i++) {
            if (rows[i].member == member) return i;
        }
        return -1;
    }

    public boolean contains(T member) {
        return indexOf(member) >= 0;
    }

    @Override
    public Iterator<T> iterator() {
        return new Iterator<>() {
            private final long expected = lease;
            private int cursor;

            @Override
            public boolean hasNext() {
                if (!open || expected != lease) throw new IllegalStateException("Expired candidate iterator");
                return cursor < size;
            }

            @Override
            public T next() {
                if (!hasNext()) throw new NoSuchElementException();
                return rows[cursor++].member;
            }
        };
    }

    @Override
    public void close() {
        index.checkThread();
        if (!open) return;
        open = false;
        Arrays.fill(rows, 0, size, null);
        size = 0;
        index.recycle(this);
    }
}
