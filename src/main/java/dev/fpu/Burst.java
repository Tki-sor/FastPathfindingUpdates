package dev.fpu;

import dev.fpu.index.OrderedProjection;
import java.util.Arrays;
import java.util.List;

/** World-local, owner-thread-only. Plans are ordered copies, never predicate results. */
final class Burst<T> {
    private Object source, token;
    private int tick, size, count, cursor;
    private int lastX, lastZ;
    private boolean canRefine;
    private List<T> column;
    private final long[] keys = new long[4];
    @SuppressWarnings("unchecked")
    private final List<T>[] plans = (List<T>[]) new List<?>[4];

    boolean matches(Object source, int tick, int size) {
        return this.source == source && this.tick == tick && this.size == size && Changes.valid(token);
    }
    void clear() {
        source = token = null;
        forgetColumn();
        if (count > 0) Arrays.fill(plans, 0, count, null);
        count = cursor = 0;
    }
    void bind(Object source, int tick, int size, Object token) {
        clear();
        this.source = source;
        this.tick = tick;
        this.size = size;
        this.token = token;
    }
    static long cell(int x, int z, int grid) {
        return ((long)Math.floorDiv(x,grid) << 32) | (Math.floorDiv(z,grid) & 0xffffffffL);
    }
    List<T> find(long key) {
        for (int i=0; i<count; i++) if (keys[i] == key) return plans[i];
        return null;
    }

    /**
     * Call after matches, or immediately after a rebuild. Only a second
     * consecutive lookup of the same column pays for a narrower plan.
     * The four whole-cell plans remain usable for neighboring positions.
     */
    List<T> lookup(int x, int z, int grid, OrderedProjection<T> projection) {
        if (projection != null && canRefine && lastX == x && lastZ == z) {
            if (column == null) column = projection.column(x,z);
            return column;
        }
        var plan = find(cell(x,z,grid));
        if (projection != null && plan != null) remember(x,z,plan);
        else forgetColumn();
        return plan;
    }

    private void remember(int x, int z, List<T> plan) {
        lastX = x;
        lastZ = z;
        canRefine = !plan.isEmpty();
        column = null;
    }

    void forgetColumn() {
        canRefine = false;
        column = null;
    }

    boolean hasColumn() { return column != null; }
    boolean isColumn(List<T> plan) { return plan != null && column == plan; }

    void putProjection(int x, int z, int grid, List<T> plan) {
        put(cell(x,z,grid),plan);
        remember(x,z,plan);
    }

    void put(long key, List<T> plan) {
        forgetColumn();
        keys[cursor] = key;
        plans[cursor] = plan;
        if (count < plans.length) count++;
        cursor = (cursor + 1) % plans.length;
    }
}
