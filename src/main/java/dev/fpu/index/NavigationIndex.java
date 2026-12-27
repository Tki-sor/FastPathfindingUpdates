package dev.fpu.index;

import dev.fpu.index.Entry.Bucket;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Objects;

/**
 * Conservative XZ broad phase owned by one world's server thread. No game methods are
 * invoked here. The caller must supply the actual navigation owner's coordinates and
 * the path's last node, and must keep the game's exact predicate on every candidate.
 *
 * <p>Use beginSync/track/endSync to rescan the true set before each query. Alternatively,
 * callers that can cover every mutation may mark rows dirty and refresh incrementally.
 * In that case the original iteration order must be supplied after any set change.</p>
 */
public final class NavigationIndex<T> {
    private final Thread owner = Thread.currentThread();
    private final int grid, maxCells, minSize;
    private final IdentityHashMap<T, Entry<T>> members = new IdentityHashMap<>();
    private final IdentityHashMap<Object, Entry<T>> navigations = new IdentityHashMap<>();
    private final IdentityHashMap<Object, Entry<T>> paths = new IdentityHashMap<>();
    private final HashMap<Long, Bucket<T>> cells = new HashMap<>();
    private final Bucket<T> global = new Bucket<>(0);
    private final Bucket<T> dirty = new Bucket<>(0);
    private final ArrayList<Entry<T>> order = new ArrayList<>();
    private CandidateBuffer<T> free;
    private boolean validOrder = true, syncing, timing;
    private long syncId, queryId;
    private int seen, pendingRebuilds, lastRebuilds;

    public NavigationIndex(int grid, int limit, int minSize) {
        if (grid <= 0 || limit <= 0 || minSize < 0) {
            throw new IllegalArgumentException("Expected positive grid and limit, nonnegative minSize");
        }
        this.grid = grid;
        this.maxCells = limit;
        this.minSize = minSize;
    }

    void checkThread() {
        if (Thread.currentThread() != owner) throw new IllegalStateException("Wrong world thread");
    }

    public int size() { checkThread(); return members.size(); }
    public int globalCount() { checkThread(); return global.size; }
    public int dirtyCount() { checkThread(); return dirty.size; }
    public int rebuiltCount() { checkThread(); return lastRebuilds; }
    public void setTiming(boolean enabled) { checkThread(); timing = enabled; }

    /** Start an ordered pass. Abort a partial pass with clear(). */
    public void beginSync() {
        checkThread();
        if (syncing) throw new IllegalStateException("Incomplete ordered pass");
        syncing = true;
        validOrder = false;
        seen = 0;
        if (++syncId == 0) {
            for (Entry<T> row : members.values()) row.lastSync = 0;
            syncId = 1;
        }
    }

    private void visit(Entry<T> row) {
        if (row.lastSync == syncId) throw new IllegalArgumentException("Repeated set member");
        row.lastSync = syncId;
        row.ordinal = seen;
        if (seen == order.size()) order.add(row);
        else if (order.get(seen) != row) order.set(seen, row);
        seen++;
    }

    public void endSync() {
        checkThread();
        if (!syncing) throw new IllegalStateException("No ordered pass");
        if (seen != members.size()) {
            Iterator<Entry<T>> iterator = members.values().iterator();
            while (iterator.hasNext()) {
                Entry<T> row = iterator.next();
                if (row.lastSync != syncId) {
                    detach(row);
                    iterator.remove();
                }
            }
        }
        while (order.size() > seen) order.remove(order.size() - 1);
        syncing = false;
        validOrder = true;
    }

    /** Incremental mode: never substitute insertion order for the actual set order. */
    public void reorder(Iterable<T> original) {
        beginSync();
        try {
            for (T member : original) {
                Entry<T> row = members.get(member);
                if (row == null) throw new IllegalArgumentException("Untracked set member");
                visit(row);
            }
            if (seen != members.size()) throw new IllegalArgumentException("Incomplete set order");
            endSync();
        } finally {
            if (syncing) clear();
        }
    }

    private Entry<T> row(T member, Object navigation, Object path) {
        checkThread();
        Objects.requireNonNull(member);
        // Most full scans retain the same order. Skip the member lookup in this case.
        Entry<T> row = syncing && seen < order.size() ? order.get(seen) : null;
        if (row == null || row.member != member) row = members.get(member);
        if (row == null) {
            row = new Entry<>(member);
            members.put(member, row);
            if (!syncing) {
                row.ordinal = order.size();
                order.add(row);
                validOrder = false;
            }
        }
        if (syncing) visit(row);
        if (navigation != row.navigation) {
            unlink(row, false);
            row.navigation = navigation;
            if (navigation != null) row.nextForNavigation = navigations.put(navigation, row);
        }
        if (path != row.path) {
            unlink(row, true);
            row.path = path;
            if (path != null) row.nextForPath = paths.put(path, row);
        }
        return row;
    }

    private void unlink(Entry<T> row, boolean byPath) {
        Object key = byPath ? row.path : row.navigation;
        if (key == null) return;
        IdentityHashMap<Object, Entry<T>> heads = byPath ? paths : navigations;
        Entry<T> previous = heads.get(key);
        Entry<T> next = byPath ? row.nextForPath : row.nextForNavigation;
        if (previous == row) {
            if (next == null) heads.remove(key);
            else heads.put(key, next);
        } else if (byPath) {
            while (previous.nextForPath != row) previous = previous.nextForPath;
            previous.nextForPath = next;
        } else {
            while (previous.nextForNavigation != row) previous = previous.nextForNavigation;
            previous.nextForNavigation = next;
        }
        if (byPath) row.nextForPath = null;
        else row.nextForNavigation = null;
    }

    /**
     * Refresh an entry. Pass zero remaining nodes only when the predicate cannot match
     * and the next activation is observable. For unknown pure predicates use global().
     */
    public void track(T member, Object navigation, Object path, double x, double z,
                      int endX, int endZ, int remaining) {
        Entry<T> row = row(member, navigation, path);
        if (!row.known || row.remaining != remaining || row.x != x || row.z != z
                || row.endX != endX || row.endZ != endZ) {
            if (remaining == 0) {
                unplace(row);
            } else if (remaining < 0 || !(Math.abs(x) <= 0x1p31 && Math.abs(z) <= 0x1p31)) {
                makeGlobal(row);
            } else {
                place(row, (x + endX) * 0.5, (z + endZ) * 0.5, remaining);
            }
            row.x = x;
            row.z = z;
            row.endX = endX;
            row.endZ = endZ;
            row.remaining = remaining;
            row.known = true;
        }
        clean(row);
    }

    public void global(T member, Object navigation, Object path) {
        Entry<T> row = row(member, navigation, path);
        row.known = false;
        makeGlobal(row);
        clean(row);
    }

    private void makeGlobal(Entry<T> row) {
        if (row.globalPosition < 0) {
            unplace(row);
            global.add(row, Bucket.GLOBAL);
        }
    }

    static long key(int x, int z) {
        return ((long) x << 32) | (z & 0xffffffffL);
    }

    private void place(Entry<T> row, double cx, double cz, int radius) {
        // Round outwards. Bounds stay in long until both coordinate and span checks pass.
        long left = (long) Math.floor(Math.nextDown(cx - radius) / grid);
        long right = (long) Math.floor(Math.nextUp(cx + radius) / grid);
        long front = (long) Math.floor(Math.nextDown(cz - radius) / grid);
        long back = (long) Math.floor(Math.nextUp(cz + radius) / grid);
        long width = right - left + 1;
        long height = back - front + 1;
        if (left < Integer.MIN_VALUE || front < Integer.MIN_VALUE
                || right > Integer.MAX_VALUE || back > Integer.MAX_VALUE
                || width > maxCells || height > maxCells || width * height > maxCells) {
            makeGlobal(row);
            return;
        }
        if (row.cellCount > 0 && row.minX == left && row.maxX == right
                && row.minZ == front && row.maxZ == back) return;
        unplace(row);
        row.minX = (int) left;
        row.maxX = (int) right;
        row.minZ = (int) front;
        row.maxZ = (int) back;
        row.reserve((int) (width * height));
        for (long x = left; x <= right; x++) {
            for (long z = front; z <= back; z++) {
                long key = key((int) x, (int) z);
                Bucket<T> cell = cells.get(key);
                if (cell == null) {
                    cell = new Bucket<>(key);
                    cells.put(key, cell);
                }
                row.attach(cell);
            }
        }
        if (pendingRebuilds < Integer.MAX_VALUE) pendingRebuilds++;
    }

    private void unplace(Entry<T> row) {
        if (row.globalPosition >= 0) global.removeAt(row.globalPosition);
        while (row.cellCount != 0) {
            Bucket<T> old = row.detachLast();
            if (old.size == 0) cells.remove(old.key);
        }
    }

    private void clean(Entry<T> row) {
        if (row.dirtyPosition >= 0) dirty.removeAt(row.dirtyPosition);
    }

    private void mark(Entry<T> row) {
        if (row != null && row.dirtyPosition < 0) dirty.add(row, Bucket.DIRTY);
    }

    public void markDirty(T member) {
        checkThread();
        mark(members.get(member));
    }

    public void markPathDirty(Object path) {
        checkThread();
        for (Entry<T> row = paths.get(path); row != null; row = row.nextForPath) mark(row);
    }

    public void markNavigationDirty(Object navigation) {
        checkThread();
        for (Entry<T> row = navigations.get(navigation); row != null; row = row.nextForNavigation) mark(row);
    }

    private void detach(Entry<T> row) {
        unplace(row);
        clean(row);
        unlink(row, false);
        unlink(row, true);
    }

    public void remove(T member) {
        checkThread();
        if (syncing) throw new IllegalStateException("Use endSync to remove missing members");
        Entry<T> row = members.remove(member);
        if (row == null) return;
        detach(row);
        Entry<T> last = order.remove(order.size() - 1);
        if (last != row) {
            last.ordinal = row.ordinal;
            order.set(last.ordinal, last);
        }
        validOrder = false;
    }

    public void clear() {
        checkThread();
        members.clear();
        navigations.clear();
        paths.clear();
        cells.clear();
        global.clear();
        dirty.clear();
        order.clear();
        syncing = false;
        validOrder = true;
        lastRebuilds = pendingRebuilds = 0;
        free = null;
    }

    /** Returns null for the original loop, including when iteration order is unverified. */
    public CandidateBuffer<T> query(int blockX, int blockZ, boolean baseline) {
        checkThread();
        if (!validOrder) return null;
        return select(blockX, blockZ, baseline, false);
    }

    /** Always generate the shadow plan, including for dense sets. */
    public CandidateBuffer<T> plan(int blockX, int blockZ, boolean baseline) {
        checkThread();
        if (!validOrder) throw new IllegalStateException("Refresh the original iteration order");
        return select(blockX, blockZ, baseline, true);
    }

    private CandidateBuffer<T> select(int x, int z, boolean baseline, boolean force) {
        int size = members.size();
        lastRebuilds = pendingRebuilds;
        pendingRebuilds = 0;
        if (!force && (size < minSize || 3L * dirty.size >= size || 2L * lastRebuilds > size)) {
            return null;
        }
        long start = timing ? System.nanoTime() : 0;
        if (++queryId == 0) {
            for (Entry<T> row : order) row.lastQuery = 0;
            queryId = 1;
        }
        // For integral grid sizes floor((integer + 0.5) / grid) == floorDiv(integer, grid).
        Bucket<T> cell = cells.get(key(Math.floorDiv(x, grid), Math.floorDiv(z, grid)));
        CandidateBuffer<T> result = free;
        if (result == null) result = new CandidateBuffer<>(this);
        else free = result.nextFree;
        result.open();
        if (cell != null) collect(cell, result, baseline);
        collect(dirty, result, baseline);
        collect(global, result, baseline);
        long collected = timing ? System.nanoTime() : 0;
        if (baseline) {
            for (int i = 0; i < size; i++) {
                Entry<T> row = order.get(i);
                if (row.lastQuery == queryId) result.append(row);
            }
        }
        if (!force && 4L * result.size() >= 3L * size) {
            result.close();
            return null;
        }
        if (!baseline) result.sort();
        if (timing) {
            result.collectNanos = collected - start;
            result.sortNanos = System.nanoTime() - collected;
        }
        return result;
    }

    private void collect(Bucket<T> bucket, CandidateBuffer<T> result, boolean baseline) {
        for (int i = 0; i < bucket.size; i++) {
            Entry<T> row = bucket.entries[i];
            if (row.lastQuery == queryId) continue;
            row.lastQuery = queryId;
            if (!baseline) result.append(row);
        }
    }

    void recycle(CandidateBuffer<T> buffer) {
        buffer.nextFree = free;
        free = buffer;
    }
}
