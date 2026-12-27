package dev.fpu.index;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Small populations: project the ordered live paths once and materialize only
 * requested cells. Never sort, hash members, or maintain reverse links. Any
 * mutation requires rebuilding the entire projection before another lookup.
 */
public final class OrderedProjection<T> {
    private final int grid, cap;
    private final Object[] members;
    private final double[] cx, cz;
    private final int[] radius;
    private int size;

    public OrderedProjection(int capacity, int grid, int cap) {
        this.grid = grid;
        this.cap = cap;
        members = new Object[capacity];
        cx = new double[capacity];
        cz = new double[capacity];
        radius = new int[capacity];
    }

    public void reset() {
        Arrays.fill(members,0,size,null);
        size = 0;
    }

    public void add(T member, double x, double z, int endX, int endZ, int remaining) {
        if (remaining == 0) return;
        int i = size++;
        members[i] = member;
        // An outward-rounded interval of length 2r touches at most this many
        // cells per axis. If it might exceed the cap, keep it unconditionally.
        long span = (2L * remaining) / grid + 2;
        if (remaining < 0 || span > cap || span * span > cap
                || !(Math.abs(x) <= 0x1p31 && Math.abs(z) <= 0x1p31)) {
            radius[i] = -1;
        } else {
            radius[i] = remaining;
            cx[i] = (x + endX) * 0.5;
            cz[i] = (z + endZ) * 0.5;
        }
    }

    /** The returned list owns its references across eviction and nested updates. */
    @SuppressWarnings("unchecked")
    public List<T> plan(int x, int z, int population, boolean verify) {
        long left = (long)Math.floorDiv(x,grid) * grid, top = (long)Math.floorDiv(z,grid) * grid;
        long right = left + grid, bottom = top + grid;
        // Include both boundaries. Block centers are at least 0.5 from the
        // outside edge, well beyond a rounding error in the accepted range.
        var result = new ArrayList<T>(size);
        for (int i=0; i<size; i++) {
            int r = radius[i];
            if (r > 0 && (cx[i]+r < left || cx[i]-r > right || cz[i]+r < top || cz[i]-r > bottom)) continue;
            result.add((T)members[i]);
        }
        return !verify && 4L * result.size() >= 3L * population ? null : result;
    }

    /**
     * A repeated column can use the XZ disc instead of its bounding grid cells.
     * For a real hit the horizontal sum cannot exceed the three-axis sum:
     * adding a nonnegative squared Y distance is monotone, including rounding.
     * Keep equality and all global entries. The original predicate still reads
     * Y, delay and path state each time. Never expose our reusable backing arrays.
     */
    @SuppressWarnings("unchecked")
    public List<T> column(int x, int z) {
        double bx = x + 0.5, bz = z + 0.5;
        ArrayList<T> result = null;
        for (int i=0; i<size; i++) {
            int r = radius[i];
            if (r > 0) {
                double dx = bx - cx[i], dz = bz - cz[i];
                if (dx*dx + dz*dz > (double)r*r) continue;
            }
            if (result == null) result = new ArrayList<>();
            result.add((T)members[i]);
        }
        return result == null ? Collections.emptyList() : result;
    }
}
