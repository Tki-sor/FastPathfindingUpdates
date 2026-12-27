package dev.fpu.index;

import java.lang.reflect.Field;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** No game libraries or test runner required. */
public final class IndexTest {
    private IndexTest() {}

    public static void main(String[] args) throws Exception {
        long seed = args.length > 0 ? Long.decode(args[0]) : 0x46_50_55_31L;
        int steps = args.length > 1 ? Integer.parseInt(args[1]) : 100_000;
        int[] grids = args.length > 2 ? new int[]{Integer.parseInt(args[2])} : new int[]{16, 32, 64};
        System.out.printf("java=%s seed=%d steps=%d%n", Runtime.version(), seed, steps);
        vectors();
        identityAndOrder();
        fallbacks();
        System.out.println("fixed vectors, shared references, order, rollover, nesting, safety gates: PASS");
        projectionVectors();
        System.out.println("ordered projection, negative cells, extremes, reset, density gate: PASS");
        for (int grid : grids) Replay.run(seed, steps, grid);
    }

    static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }

    private static double d2(int bx, int by, int bz, double cx, double cy, double cz) {
        double dx = bx + 0.5 - cx, dy = by + 0.5 - cy, dz = bz + 0.5 - cz;
        return dx * dx + dy * dy + dz * dz;
    }

    private static void vectors() {
        NavigationIndex<Object> index = new NavigationIndex<>(32, 64, 0);
        Object mob = new Object(), nav = new Object(), path = new Object();
        index.track(mob, nav, path, 0, 0, 20, 0, 12);
        index.reorder(List.of(mob));
        check(d2(10, 64, 9, 10, 64, 0) == 90.75, "off-path interior");
        expect(index, 10, 9, mob);
        check(d2(10, 64, 12, 10, 64, 0) == 156.75, "off-path exterior");
        // Both are in the same XZ cell. The game rejects the second and the high Y case.
        expect(index, 10, 12, mob);
        check(d2(10, 300, 9, 10, 64, 0) > 144, "vertical false positive");
        check(d2(22, 64, 0, 10.5, 64.5, 0.5) == 144, "strict equality excluded");
        index.track(mob, nav, path, 1, 1, 20, 0, 12);
        expect(index, 22, 0, mob);
        // Replace the last node in place while leaving the original target at (20, 64, 0).
        index.track(mob, nav, path, 0, 0, -64, -64, 1);
        for (int x : new int[]{-33, -32}) for (int z : new int[]{-33, -32}) expect(index, x, z, mob);
        expect(index, 10, 0);
        index.track(mob, nav, path, 0, 0, -64, -64, 0);
        expect(index, -32, -32);
        index.markPathDirty(path);
        expect(index, -32, -32, mob);
        index.track(mob, nav, path, 0, 0, -64, -64, 70);
        expect(index, 10, 0, mob);
        index.track(mob, nav, path, Integer.MAX_VALUE, Integer.MIN_VALUE,
                Integer.MAX_VALUE, Integer.MIN_VALUE, 1);
        expect(index, Integer.MAX_VALUE, Integer.MIN_VALUE, mob);
        check(index.globalCount() == 0, "finite extreme projected without overflow");
        index.track(mob, nav, path, 0, 0, 0, 0, Integer.MAX_VALUE);
        check(index.globalCount() == 1, "wide span fallback");
        index.track(mob, nav, path, Double.NaN, 0, 0, 0, 1);
        expect(index, Integer.MIN_VALUE, Integer.MIN_VALUE, mob);
        index.track(mob, nav, path, 0, Double.POSITIVE_INFINITY, 0, 0, 1);
        check(index.globalCount() == 1, "unsafe coordinates");
        index.track(mob, nav, path, 0, 0, 0, 0, Integer.MIN_VALUE);
        check(index.globalCount() == 1, "invalid radius");
        for (int x : new int[]{-1, 0, 1, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            for (int z : new int[]{-1, 0, 1, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
                long key = NavigationIndex.key(x, z);
                check((int) (key >> 32) == x && (int) key == z, "reversible key");
            }
        }
        // A 2^32 by 2^32 projection could overflow a long product before the limit check.
        NavigationIndex<Object> unit = new NavigationIndex<>(1, 64, 0);
        unit.track(mob, nav, path, 0, 0, 0, 0, Integer.MAX_VALUE);
        check(unit.globalCount() == 1, "span rejected before multiplication");
    }

    private static void expect(NavigationIndex<Object> index, int x, int z, Object... expected) {
        try (CandidateBuffer<Object> a = index.plan(x, z, false);
             CandidateBuffer<Object> b = index.plan(x, z, true)) {
            check(a.size() == expected.length && b.size() == a.size(), "candidate count");
            for (int i = 0; i < expected.length; i++) {
                check(a.get(i) == expected[i] && b.get(i) == expected[i], "identity/order");
                check(a.indexOf(expected[i]) == i && b.contains(expected[i]), "identity membership");
            }
        }
    }

    private static void projectionVectors() {
        Object a = new String("same"), b = new String("same"), c = new String("same"), d = new Object();
        OrderedProjection<Object> projection = new OrderedProjection<>(4, 32, 64);
        projection.add(c, 0, 0, 20, 0, 12);
        projection.add(b, 0, 0, 0, 0, 0);
        projection.add(a, 0, 0, 0, 0, -1);
        projection.add(d, 600, 600, 600, 600, 1);
        List<Object> outer = projection.plan(10, 9, 4, false);
        expectProjection(outer, c, a);
        expectProjection(projection.plan(10, 12, 4, true), c, a);
        expectProjection(projection.plan(-512, -512, 4, false), a);
        projection.reset();
        projection.add(a, 0, 0, -64, -64, 1);
        projection.add(b, -32, -32, -32, -32, 2);
        projection.add(c, -32.5, -31.5, -32, -32, 1);
        projection.add(d, 300, 300, 300, 300, 1);
        for (int x : new int[]{-33, -32}) for (int z : new int[]{-33, -32}) {
            expectProjection(projection.plan(x, z, 4, true), a, b, c);
            check(projection.plan(x, z, 4, false) == null, "projection fallback at exactly 75%");
        }
        projection.reset();
        expectProjection(projection.plan(-33, -32, 4, false));
        expectProjection(outer, c, a); // Rebuilding for a nested update must leave the outer snapshot intact.

        int lo = Integer.MIN_VALUE, hi = Integer.MAX_VALUE;
        for (int grid : new int[]{1, 16, 31, 32, 64, 4096}) {
            OrderedProjection<Object> edge = new OrderedProjection<>(4, grid, 64);
            edge.add(a, hi, lo, hi, lo, 1);
            edge.add(b, lo, hi, lo, hi, 1);
            // The outermost cell bounds can extend beyond an int even for legal block coordinates.
            expectProjection(edge.plan(hi, lo, 2, false), a);
            expectProjection(edge.plan(lo, hi, 2, false), b);
            edge.reset();
            edge.add(a, Double.NaN, 0, 0, 0, 1);
            edge.add(b, 0, Double.NEGATIVE_INFINITY, 0, 0, 1);
            edge.add(c, 0, 0, 0, 0, hi);
            edge.add(d, 0, 0, 0, 0, lo);
            expectProjection(edge.plan(lo, hi, 4, true), a, b, c, d);
            check(edge.plan(lo, hi, 4, false) == null, "projection global density");
        }
    }

    private static void expectProjection(List<Object> actual, Object... expected) {
        check(actual != null && actual.size() == expected.length, "projection size");
        for (int i = 0; i < expected.length; i++) {
            check(actual.get(i) == expected[i], "projection identity and order");
        }
    }

    private static void identityAndOrder() throws ReflectiveOperationException {
        NavigationIndex<Object> index = new NavigationIndex<>(32, 64, 0);
        Object a = new String("same"), b = new String("same"), c = new String("same");
        Object nav = new Object(), other = new Object(), path = new Object();
        index.beginSync();
        index.track(a, nav, path, 0, 0, 0, 0, 12);
        index.global(b, other, path);
        index.track(c, nav, path, 0, 0, 0, 0, 12);
        check(index.query(0, 0, false) == null, "incomplete pass");
        index.endSync();
        index.markNavigationDirty(nav);
        check(index.dirtyCount() == 2, "shared navigation");
        index.markPathDirty(path);
        index.markDirty(a);
        check(index.dirtyCount() == 3, "shared path");
        expect(index, 0, 0, a, b, c);
        expect(index, 999, 999, a, b, c);
        index.remove(b);
        check(index.globalCount() == 0 && index.dirtyCount() == 2, "detached dirty global");
        index.global(b, other, path);
        check(index.query(0, 0, false) == null, "same-size mutation requires reorder");
        index.reorder(List.of(c, a, b));
        expect(index, 0, 0, c, a, b);
        // Force the unsigned generation counters through zero while a parent snapshot is live.
        Field queryId = NavigationIndex.class.getDeclaredField("queryId");
        Field syncId = NavigationIndex.class.getDeclaredField("syncId");
        queryId.setAccessible(true);
        syncId.setAccessible(true);
        queryId.setLong(index, 0);
        try (CandidateBuffer<Object> parent = index.plan(0, 0, false)) {
            Iterator<Object> it = parent.iterator();
            check(it.next() == c, "outer first");
            queryId.setLong(index, -1);
            syncId.setLong(index, -1);
            index.beginSync();
            index.global(b, other, path);
            index.track(a, other, new Object(), 8, 8, 8, 8, 1);
            index.endSync();
            expect(index, 8, 8, b, a);
            index.markNavigationDirty(nav);
            check(index.dirtyCount() == 0, "no stale navigation reference");
            index.markPathDirty(path);
            check(index.dirtyCount() == 1, "no stale path reference");
            index.clear();
            check(it.next() == a && it.next() == b && !it.hasNext(), "outer order after inner clear");
        }
        expect(index, 8, 8);
        check(index.size() == 0 && index.globalCount() == 0 && index.dirtyCount() == 0, "unload");
    }

    private static void fallbacks() throws InterruptedException {
        NavigationIndex<Object> index = new NavigationIndex<>(32, 64, 4);
        Object[] members = new Object[12];
        for (int i = 0; i < members.length; i++) members[i] = new Object();
        index.beginSync();
        index.global(members[0], null, null);
        index.endSync();
        check(index.query(0, 0, false) == null, "small set");
        index.beginSync();
        for (Object member : members) index.track(member, member, member, 0, 0, 0, 0, 1);
        index.endSync();
        check(index.query(500, 0, false) == null && index.rebuiltCount() == members.length, "churn");
        check(index.query(0, 0, false) == null, "dense");
        try (CandidateBuffer<Object> result = index.query(500, 0, false)) {
            check(result != null && result.size() == 0, "empty but valid selection");
            check(result.sortNanos() == 0 && result.collectNanos() == 0, "timers off");
        }
        for (int i = 0; i < 4; i++) index.markDirty(members[i]);
        check(index.query(500, 0, false) == null, "dirty overload");
        AtomicBoolean rejected = new AtomicBoolean();
        Thread other = new Thread(() -> {
            try {
                index.markDirty(members[5]);
            } catch (IllegalStateException expected) {
                rejected.set(true);
            }
        });
        other.start();
        other.join();
        check(rejected.get() && index.dirtyCount() == 4, "world thread ownership");
    }
}
