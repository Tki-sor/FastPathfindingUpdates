package dev.fpu.index;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

/**
 * Pure Java differential fixture. Four disjoint object graphs replay the same command
 * stream. The oracle never creates an index. This is not a game-server benchmark.
 */
final class Replay {
    private static final int COUNT = 128;
    private enum Mode { ORIGINAL, SCAN, INCREMENTAL, PROJECTION }
    private enum Op {
        MOVE, TELEPORT, TRANSFER, RIDER, DISMOUNT, SWITCH_PATH, SHARE_PATH, STOP,
        EXTEND, ADVANCE, REWIND, TRUNCATE, END_NODE, FINISH, RESTART, REINSERT,
        UNLOAD, REPLACE_SET, CUSTOM_EFFECT, DELAY, BLOCK
    }
    private record Event(Op op, int actor, int other, int x, int z, int value) {
        static Event generate(Random r) {
            return new Event(Op.values()[r.nextInt(Op.values().length)], r.nextInt(COUNT),
                    r.nextInt(COUNT), 32 * (r.nextInt(25) - 12) + r.nextInt(3) - 1,
                    32 * (r.nextInt(25) - 12) + r.nextInt(3) - 1, r.nextInt(80) + 1);
        }
    }
    private record Block(int dim, int x, int y, int z) {}
    private record Hit(int tick, int dim, int member, int navigation, int path) {}

    private static final class Route {
        final int id;
        int x, z, count, next;

        Route(int id, int x, int z, int count) {
            this.id = id;
            this.x = x;
            this.z = z;
            this.count = count;
        }
    }

    private static final class Mob {
        final int id;
        int dim;
        Mob navigation = this; // An instance owns its own position and path, or rides another.
        double x, z;
        Route route;
        int delayedUntil;

        Mob(int id, Random r) {
            this.id = id;
            dim = id % 2;
            x = r.nextInt(768) - 384;
            z = r.nextInt(768) - 384;
            route = new Route(id, (int) x + 20, (int) z, r.nextInt(40) + 1);
        }

        @Override
        public int hashCode() {
            return id & 63; // Deterministic collisions, including delete/re-add order changes.
        }
    }

    private static final class Level {
        HashSet<Mob> members = new HashSet<>();
        final NavigationIndex<Mob> index;
        final OrderedProjection<Mob> projection;

        Level(Mode mode, int grid) {
            index = mode == Mode.SCAN || mode == Mode.INCREMENTAL ? new NavigationIndex<>(grid, 64, 8) : null;
            projection = mode == Mode.PROJECTION ? new OrderedProjection<>(COUNT, grid, 64) : null;
        }

        void sync() {
            index.beginSync();
            for (Mob m : members) refresh(m);
            index.endSync();
        }

        void refresh(Mob m) {
            Mob nav = m.navigation;
            Route p = nav.route;
            if (nav.id % 23 == 0) index.global(m, nav, p); // Pure custom predicate.
            else if (p == null || p.next >= p.count) index.track(m, nav, p, 0, 0, 0, 0, 0);
            else index.track(m, nav, p, nav.x, nav.z, p.x, p.z, p.count - p.next);
        }

        List<Mob> project(Block block, List<Hit> reference) {
            projection.reset();
            for (Mob member : members) {
                Mob nav = member.navigation;
                Route p = nav.route;
                if (nav.id % 23 == 0) projection.add(member, 0, 0, 0, 0, -1);
                else if (p != null && p.next < p.count) {
                    projection.add(member, nav.x, nav.z, p.x, p.z, p.count - p.next);
                }
            }
            // Verify the entire plan even when the dense-case gate will keep the original loop.
            var shadow = projection.plan(block.x, block.z, members.size(), true);
            int cursor = 0;
            for (Mob member : members) {
                if (cursor < shadow.size() && shadow.get(cursor) == member) cursor++;
            }
            if (cursor != shadow.size()) throw new AssertionError("projection membership or order");
            int matched = 0;
            for (Mob candidate : shadow) {
                if (matched < reference.size() && candidate.id == reference.get(matched).member) matched++;
            }
            if (matched != reference.size()) throw new AssertionError("projection missed a hit");
            var selected = projection.plan(block.x, block.z, members.size(), false);
            boolean dense = 4L * shadow.size() >= 3L * members.size();
            if (dense ? selected != null : !shadow.equals(selected)) throw new AssertionError("projection density gate");
            return selected;
        }
    }

    private final Mode mode;
    private final Mob[] mobs = new Mob[COUNT];
    private final Level[] levels;
    private final List<Hit> hits = new ArrayList<>();
    private final List<Mob> pending = new ArrayList<>();
    private long exact, recomputed, fallback, updates;

    private Replay(Mode mode, long seed, int grid) {
        this.mode = mode;
        levels = new Level[]{new Level(mode, grid), new Level(mode, grid)};
        Random r = new Random(seed ^ 0x5a5a5a5aL);
        for (int i = 0; i < COUNT; i++) {
            Mob m = mobs[i] = new Mob(i, r);
            levels[m.dim].members.add(m);
        }
        if (mode == Mode.INCREMENTAL) for (Level level : levels) level.sync();
    }

    private void dirtyPath(Route p) {
        if (mode == Mode.INCREMENTAL && p != null) {
            for (Level level : levels) level.index.markPathDirty(p);
        }
    }

    private void dirtyNav(Mob m) {
        if (mode == Mode.INCREMENTAL) {
            for (Level level : levels) level.index.markNavigationDirty(m);
        }
    }

    private void transfer(Mob m, int destination) {
        if (m.dim >= 0) {
            Level old = levels[m.dim];
            old.members.remove(m);
            if (mode == Mode.INCREMENTAL) {
                old.index.remove(m);
                old.index.reorder(old.members);
            }
        }
        m.dim = destination;
        if (destination >= 0) {
            Level level = levels[destination];
            level.members.add(m);
            if (mode == Mode.INCREMENTAL) {
                level.refresh(m);
                level.index.reorder(level.members);
            }
        }
    }

    private void change(Event event, int step) {
        Mob m = mobs[event.actor], other = mobs[event.other];
        if (m.dim < 0) transfer(m, event.value & 1);
        Route p = m.route;
        switch (event.op) {
            case MOVE, TELEPORT -> {
                dirtyNav(m);
                if (event.op == Op.MOVE) {
                    m.x += event.x / 400.0;
                    m.z += event.z / 400.0;
                } else {
                    m.x = event.x;
                    m.z = event.z;
                }
            }
            case TRANSFER -> transfer(m, 1 - m.dim);
            case REINSERT -> transfer(m, m.dim);
            case UNLOAD -> transfer(m, -1);
            case REPLACE_SET -> {
                Level level = levels[m.dim];
                ArrayList<Mob> reversed = new ArrayList<>(level.members);
                Collections.reverse(reversed);
                level.members = new HashSet<>(reversed);
                if (mode == Mode.INCREMENTAL) level.index.reorder(level.members);
            }
            case RIDER, DISMOUNT -> {
                if (mode == Mode.INCREMENTAL) levels[m.dim].index.markDirty(m);
                m.navigation = event.op == Op.RIDER ? other : m;
            }
            case STOP, SWITCH_PATH, SHARE_PATH -> {
                dirtyNav(m);
                m.route = switch (event.op) {
                    case STOP -> null;
                    case SHARE_PATH -> other.route;
                    default -> new Route(COUNT + step, event.x, event.z, event.value);
                };
            }
            case DELAY -> m.delayedUntil = step / 4 + 6;
            case CUSTOM_EFFECT, BLOCK -> { }
            default -> {
                if (p == null) return;
                dirtyPath(p);
                switch (event.op) {
                    case EXTEND -> p.count += event.value;
                    case ADVANCE -> p.next = Math.min(p.count, p.next + event.value);
                    case REWIND -> p.next = Math.max(0, p.next - event.value);
                    case TRUNCATE -> p.count = Math.max(0, p.count - event.value);
                    case END_NODE -> { p.x = event.x; p.z = event.z; }
                    case FINISH -> p.next = p.count;
                    case RESTART -> { p.next = 0; p.count = event.value; }
                    default -> throw new AssertionError(event);
                }
            }
        }
    }

    private Block probe(Event e) {
        Mob m = mobs[e.actor], nav = m.navigation;
        Route p = nav.route;
        int dim = m.dim < 0 ? e.value & 1 : m.dim;
        if (p == null || e.value % 5 == 0) return new Block(dim, e.x, 64, e.z);
        int x = (int) Math.floor((nav.x + p.x) * 0.5);
        int z = (int) Math.floor((nav.z + p.z) * 0.5);
        return switch (e.value % 7) {
            case 0 -> new Block(dim, x, 320, z);
            case 1 -> new Block(dim, x + p.count - p.next, 64, z);
            case 2 -> new Block(dim, x, 64, z - p.count + p.next);
            default -> new Block(dim, x, 64, z);
        };
    }

    private static boolean shouldRecompute(Mob nav, Block b, int tick) {
        if (nav.id % 23 == 0) return Math.floorMod(b.x + b.z + nav.id, 13) == 0;
        Route p = nav.route;
        if (tick < nav.delayedUntil || p == null || p.count == 0 || p.next >= p.count) return false;
        double dx = b.x + 0.5 - (nav.x + p.x) * 0.5;
        double dy = b.y + 0.5 - 64.0;
        double dz = b.z + 0.5 - (nav.z + p.z) * 0.5;
        double radius = p.count - p.next;
        return dx * dx + dy * dy + dz * dz < radius * radius;
    }

    private void verifyPlan(Level level, Block b, CandidateBuffer<Mob> sorted) {
        try (CandidateBuffer<Mob> baseline = level.index.plan(b.x, b.z, true)) {
            if (sorted.size() != baseline.size()) throw new AssertionError("plan size");
            int ordinal = 0;
            for (Mob m : level.members) {
                if (ordinal < sorted.size() && m == sorted.get(ordinal)) {
                    if (m != baseline.get(ordinal++)) throw new AssertionError("baseline order");
                }
            }
            if (ordinal != sorted.size()) throw new AssertionError("unexpected member or order");
        }
    }

    private void update(Block block, int step, Event event, List<Hit> reference) {
        int tick = step / 4; // Consecutive queries and teleports share a simulated tick.
        Level level = levels[block.dim];
        boolean sideEffects = event.op == Op.CUSTOM_EFFECT;
        if (mode == Mode.SCAN && !sideEffects) level.sync();
        CandidateBuffer<Mob> selected = level.index == null || sideEffects ? null
                : level.index.query(block.x, block.z, false);
        List<Mob> projected = mode == Mode.PROJECTION && !sideEffects ? level.project(block, reference) : null;
        if (selected == null && projected == null && mode != Mode.ORIGINAL) fallback++;
        hits.clear();
        pending.clear();
        updates++;
        try (selected) {
            if (selected != null) verifyPlan(level, block, selected);
            Iterable<Mob> source = selected != null ? selected : projected != null ? projected : level.members;
            for (Mob member : source) {
                Mob nav = member.navigation;
                exact++;
                if (sideEffects && member.id == event.actor) {
                    Route changed = mobs[event.other].navigation.route;
                    if (changed != null) {
                        dirtyPath(changed);
                        changed.count += 7;
                    }
                }
                if (shouldRecompute(nav, block, tick)) pending.add(member);
            }
        }
        // Phase two can contain repeated calls to the same navigation via distinct members.
        for (Mob member : pending) {
            Mob nav = member.navigation;
            hits.add(new Hit(tick, block.dim, member.id, nav.id, nav.route == null ? -1 : nav.route.id));
            nav.delayedUntil = tick + 2;
            recomputed++;
        }
    }

    private String snapshot(Block b) {
        Level level = levels[b.dim];
        StringBuilder out = new StringBuilder().append(mode).append(" hits=").append(hits).append('\n');
        for (Mob m : level.members) {
            Mob nav = m.navigation;
            Route p = nav.route;
            out.append("member=").append(m.id).append(" nav=").append(nav.id)
                    .append(" xz=").append(nav.x).append(',').append(nav.z)
                    .append(" delayedUntil=").append(nav.delayedUntil);
            if (p != null) out.append(" path=").append(p.id).append(" end=").append(p.x)
                    .append(',').append(p.z).append(" next/count=").append(p.next).append('/').append(p.count);
            out.append('\n');
        }
        return out.toString();
    }

    static void run(long seed, int steps, int grid) throws IOException {
        if (steps <= 0) throw new IllegalArgumentException("Expected a positive number of steps");
        Random r = new Random(seed);
        Replay oracle = new Replay(Mode.ORIGINAL, seed, grid);
        Replay scan = new Replay(Mode.SCAN, seed, grid);
        Replay incremental = new Replay(Mode.INCREMENTAL, seed, grid);
        Replay projection = new Replay(Mode.PROJECTION, seed, grid);
        List<Replay> worlds = List.of(oracle, scan, incremental, projection);
        for (int step = 0; step < steps; step++) {
            Event event = Event.generate(r);
            // A second same-tick teleport targets a different location before another block change.
            int repeats = event.op == Op.TELEPORT ? 2 : 1;
            for (int repeat = 0; repeat < repeats; repeat++) {
                if (repeat == 1) event = new Event(event.op, event.actor, event.other,
                        -event.x + 17, -event.z - 33, event.value);
                for (Replay replay : worlds) replay.change(event, step);
                Block block = oracle.probe(event);
                try {
                    for (Replay replay : worlds) replay.update(block, step, event, oracle.hits);
                    if (!oracle.hits.equals(scan.hits) || !oracle.hits.equals(incremental.hits)
                            || !oracle.hits.equals(projection.hits)) {
                        throw new AssertionError("recompute mismatch");
                    }
                } catch (AssertionError failure) {
                    String command = "dev.fpu.index.IndexTest " + seed + " " + (step + 1) + " " + grid;
                    String report = "replay=" + command + "\nstep=" + step + " repeat=" + repeat + " "
                            + event + " " + block + "\n" + oracle.snapshot(block)
                            + scan.snapshot(block) + incremental.snapshot(block) + projection.snapshot(block);
                    Path output = Path.of("build", "index-first-difference.txt");
                    Files.createDirectories(output.getParent());
                    Files.writeString(output, report);
                    throw new AssertionError("See " + output + ", replay " + command, failure);
                }
            }
            if (step % 12 == 11) {
                for (Level level : incremental.levels) {
                    for (Mob m : level.members) level.refresh(m);
                }
            }
        }
        System.out.printf("grid=%d updates=%d originalChecks=%d scanChecks=%d incrementalChecks=%d projectionChecks=%d "
                        + "scanFallbacks=%d incrementalFallbacks=%d projectionFallbacks=%d recomputes=%d differences=0%n",
                grid, oracle.updates, oracle.exact, scan.exact, incremental.exact, projection.exact,
                scan.fallback, incremental.fallback, projection.fallback, oracle.recomputed);
    }
}
