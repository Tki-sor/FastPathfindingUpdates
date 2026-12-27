package dev.fpu.index;

import java.util.Arrays;

/** A row belongs to a member of the original set. Navigation and path references may be shared. */
final class Entry<T> implements Comparable<Entry<T>> {
    final T member;
    Object navigation, path;
    Entry<T> nextForNavigation, nextForPath;
    int ordinal;
    long lastSync, lastQuery;

    // Geometry from the last completed update. A dirty row can still occupy its old cells.
    boolean known;
    double x, z;
    int endX, endZ, remaining;
    int minX, maxX, minZ, maxZ;
    int cellCount;
    private Bucket<T>[] cells;
    private int[] positions;
    int globalPosition = -1;
    int dirtyPosition = -1;

    Entry(T member) {
        this.member = member;
    }

    @Override
    public int compareTo(Entry<T> other) {
        return Integer.compare(ordinal, other.ordinal);
    }

    @SuppressWarnings("unchecked")
    void reserve(int count) {
        if (cells == null || cells.length < count) {
            // Only resize after detaching the old cells.
            cells = (Bucket<T>[]) new Bucket<?>[count];
            positions = new int[count];
        }
    }

    void attach(Bucket<T> cell) {
        cells[cellCount] = cell;
        cell.add(this, cellCount++);
    }

    Bucket<T> detachLast() {
        int slot = --cellCount;
        Bucket<T> cell = cells[slot];
        cell.removeAt(positions[slot]);
        cells[slot] = null;
        return cell;
    }

    private void setPosition(int slot, int position) {
        if (slot == Bucket.GLOBAL) globalPosition = position;
        else if (slot == Bucket.DIRTY) dirtyPosition = position;
        else positions[slot] = position;
    }

    /** Parallel reverse slots let a swap-remove repair the moved entry in constant time. */
    static final class Bucket<T> {
        static final int GLOBAL = -1;
        static final int DIRTY = -2;
        final long key;
        int size;
        @SuppressWarnings("unchecked")
        Entry<T>[] entries = (Entry<T>[]) new Entry<?>[4];
        private int[] slots = new int[4];

        Bucket(long key) {
            this.key = key;
        }

        void add(Entry<T> row, int slot) {
            if (size == entries.length) {
                entries = Arrays.copyOf(entries, size * 2);
                slots = Arrays.copyOf(slots, size * 2);
            }
            row.setPosition(slot, size);
            entries[size] = row;
            slots[size++] = slot;
        }

        void removeAt(int index) {
            entries[index].setPosition(slots[index], -1);
            if (index != --size) {
                entries[index] = entries[size];
                slots[index] = slots[size];
                entries[index].setPosition(slots[index], index);
            }
            entries[size] = null;
        }

        void clear() {
            Arrays.fill(entries, 0, size, null);
            size = 0;
        }
    }
}
