package dev.fpu;

import dev.fpu.index.OrderedProjection;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.io.*;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.*;
import net.minecraft.world.level.pathfinder.Path;

/**
 * Validate in actual set order. Reuse only layers whose writers are known
 * and have not changed. Never call unverified navigation or path methods.
 */
final class Preflight {
    private static final ExactTypes MOBS = new ExactTypes(Mob.class,load("/fpu-mobs.txt"));
    private static final ExactTypes NAVIGATIONS = new ExactTypes(PathNavigation.class,load("/fpu-navigations.txt"));
    private static final ExactTypes VEHICLES = new ExactTypes(Entity.class,load("/fpu-passive-vehicles.txt"));
    private static final Set<String> UNSTABLE = load("/fpu-unstable.txt");
    private static final boolean WATCHED = Changes.Watched.class.isAssignableFrom(Mob.class);
    private static final int COMPACT_LIMIT = 512;
    private static final String PRESENT = "present";
    private enum Kind { UNKNOWN, SWITCHING, STABLE }
    private static final ClassValue<Kind> KINDS = new ClassValue<>() {
        @Override protected Kind computeValue(Class<?> type) {
            return !MOBS.get(type) ? Kind.UNKNOWN : UNSTABLE.contains(type.getName()) ? Kind.SWITCHING : Kind.STABLE;
        }
    };
    private static Set<String> load(String resource) {
        try (var reader = new BufferedReader(new InputStreamReader(
                Objects.requireNonNull(Preflight.class.getResourceAsStream(resource))))) {
            return Set.copyOf(reader.lines().toList());
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    static List<Mob> cached(WorldState state, Set<Mob> original, BlockPos pos, int tick) {
        if (!WATCHED || state.bypassTick || state.syncing || state.disabled
                || original.getClass() != ObjectOpenHashSet.class
                || !state.burst.matches(original,tick,original.size())) return null;
        if (pos.getClass() != BlockPos.class && pos.getClass() != BlockPos.MutableBlockPos.class) return null;
        return state.burst.lookup(pos.getX(),pos.getZ(),Config.GRID,Config.COLUMNS ? state.projection : null);
    }

    static List<Mob> select(WorldState state, Set<Mob> original, BlockPos pos, int tick, Query metrics) {
        long start = metrics != null ? System.nanoTime() : 0;
        String reason = prepare(state,original,pos,tick,metrics);
        if (reason != null) state.burst.forgetColumn();
        long synced = metrics != null ? System.nanoTime() : 0;
        List<Mob> plan = null;
        if (PRESENT.equals(reason)) {
            plan = state.roster.presentSnapshot(original, original.size());
            reason = plan == null ? "changed" : Config.MODE == Config.Mode.SHADOW ? "shadow" : "active";
        } else if (reason == null) {
            int x = pos.getX(), z = pos.getZ();
            boolean verify = Config.MODE == Config.Mode.SHADOW;
            var reusable = WATCHED && state.roster != null ? state.projection : null;
            boolean hadColumn = metrics != null && state.burst.hasColumn();
            plan = state.burst.lookup(x,z,Config.GRID,Config.COLUMNS ? reusable : null);
            if (plan != null) {
                if (metrics != null) metrics.planReused = hadColumn || !state.burst.isColumn(plan);
            } else if (state.roster != null && state.roster.count == 0) {
                plan = Collections.emptyList();
                state.burst.put(Burst.cell(x,z,Config.GRID),plan);
            } else if (state.projection != null) {
                try {
                    plan = state.projection.plan(x,z,original.size(),verify);
                } finally {
                    if (!WATCHED) state.releaseScratch();
                }
                if (plan == null) state.bypassTick = true;
                else if (reusable != null) state.burst.putProjection(x,z,Config.GRID,plan);
            } else {
                var index = state.index;
                if (!WATCHED) state.releaseScratch();
                index.setTiming(metrics != null);
                try (var rows = verify ? index.plan(x,z,Config.BASELINE) : index.query(x,z,Config.BASELINE)) {
                    if (rows != null) {
                        if (metrics != null) metrics.sort = rows.sortNanos();
                        // Release pooled entries before running any gameplay code. Even
                        // nested updates and eviction cannot change a live iterator.
                        Mob[] snapshot = new Mob[rows.size()];
                        for (int i=0; i<snapshot.length; i++) snapshot[i] = rows.get(i);
                        plan = Arrays.asList(snapshot);
                        if (WATCHED) state.burst.put(Burst.cell(x,z,Config.GRID),plan);
                    } else if (index.rebuiltCount() <= original.size()/2) {
                        state.bypassTick = true;
                    }
                }
            }
            reason = plan == null ? "dense-or-rebuild" : verify ? "shadow" : Config.BASELINE ? "baseline" : "active";
        }
        if (metrics != null) {
            metrics.reason = reason;
            metrics.maintenance = synced - start;
            metrics.lookup = System.nanoTime() - synced - metrics.sort;
        }
        return plan;
    }

    private static String prepare(WorldState state, Set<Mob> original, BlockPos pos, int tick, Query metrics) {
        if (state.disabled) return "disabled";
        if (state.syncing) return "nested";
        if (original.getClass() != ObjectOpenHashSet.class) return "container";
        if (pos.getClass() != BlockPos.class && pos.getClass() != BlockPos.MutableBlockPos.class) return "position";
        int size = original.size();
        boolean active = Config.MODE == Config.Mode.ACTIVE;
        if (active && size < Config.MIN) {
            if (state.index != null || state.projection != null) state.discard();
            return "small";
        }
        if (!state.seenTick || state.lastTick != tick) {
            if (state.roster != null && !state.roster.matches(original,size)) state.discard();
            if (state.roster == null && state.refreshes == 0 && (state.index != null || state.projection != null))
                state.discard();
            state.seenTick = true;
            state.lastTick = tick;
            state.bypassTick = false;
            state.refreshes = 0;
            // Don't pay for building an index for isolated block updates.
            if (active && state.roster == null) return "first";
        }
        if (!state.bypassTick && state.burst.matches(original,tick,size)) {
            if (metrics != null) metrics.indexReused = true;
            return null;
        }
        state.burst.clear();
        // Bypass applies to the expensive spatial rebuild. The route roster
        // remains conservative across geometry writes only while both tokens
        // are valid. Shadow uses the same selection and observes the real loop.
        if (WATCHED && !Config.BASELINE && state.roster != null
                && state.roster.canUsePresent(original,size,state.refreshes,state.bypassTick)) {
            if (metrics != null) {
                metrics.rosterReused = true;
                metrics.pathsReused = true;
            }
            return PRESENT;
        }
        if (active && state.bypassTick) return "bypass";
        // Bound wasted work under high churn, including unknown mod writers.
        // A skipped optimization always returns the real Set iterator.
        if (active && state.refreshes >= 3) {
            state.bypassTick = true;
            return "churn";
        }
        state.refreshes++;
        Object membership = WATCHED ? Changes.membership() : null;
        Object routes = WATCHED ? Changes.paths() : null;
        Object token = WATCHED ? Changes.token() : null;
        state.syncing = true;
        boolean ok = false;
        try {
            if (size <= COMPACT_LIMIT && !Config.BASELINE) {
                state.index = null;
                if (state.projection == null || state.projectionCapacity < size) {
                    int capacity = Math.max(32, Integer.highestOneBit(Math.max(1,size - 1)) << 1);
                    state.projection = new OrderedProjection<>(capacity,Config.GRID,Config.CAP);
                    state.projectionCapacity = capacity;
                } else if (WATCHED) state.projection.reset();
            } else {
                state.prepareIndex(WATCHED);
            }
            var index = state.index;
            Roster roster = state.roster;
            boolean reuse = roster != null && roster.matches(original,size);
            boolean geometryOnly = reuse && roster.samePaths();
            if (metrics != null) {
                metrics.rosterReused = reuse;
                metrics.pathsReused = geometryOnly;
            }
            if (geometryOnly) {
                // A null path cannot become live without a route write. Keep
                // finished paths in this pass: a node index can move backwards.
                for (int i=0; i<roster.count; i++) {
                    var nav = roster.present[i];
                    project(state,((WorldState.Navigation)nav).fpu$owner(),nav,nav.getPath());
                }
            } else {
                if (index != null) index.beginSync();
                if (reuse) {
                    roster.beginPaths();
                    for (var nav : roster.ordered) {
                        if (!readPath(state,roster,((WorldState.Navigation)nav).fpu$owner(),nav)) return "custom-path";
                    }
                } else {
                    roster = WATCHED ? new Roster(original,membership) : null;
                    int ordinal = 0;
                    for (Mob mob : original) {
                        Kind type = KINDS.get(mob.getClass());
                        if (type == Kind.UNKNOWN) return "custom-mob";
                        if (type == Kind.SWITCHING) roster = null;
                        if (mob.isPassenger()) {
                            // Only the exact ordinary minecart is audited to always
                            // return null from getControllingPassenger. Boarding
                            // and leaving invalidate the membership token. Other
                            // vehicles may redirect getNavigation between calls.
                            if (!WATCHED) return "passenger";
                            var vehicle = mob.getVehicle();
                            if (vehicle == null || !VEHICLES.get(vehicle.getClass())) return "passenger";
                        }
                        var nav = mob.getNavigation();
                        if (nav == null) return "null-nav";
                        if (!NAVIGATIONS.get(nav.getClass())) return "custom-nav";
                        if (((WorldState.Navigation) nav).fpu$owner() != mob) return "foreign-owner";
                        if (roster != null) roster.ordered[ordinal++] = nav;
                        if (!readPath(state,roster,mob,nav)) return "custom-path";
                    }
                }
                if (index != null) index.endSync();
                if (roster != null) roster.bindPaths(routes);
            }
            if (roster != null) {
                if (!Changes.valid(token) || !roster.matches(original,size) || !roster.samePaths())
                    return "changed";
                state.burst.bind(original,tick,size,token);
            }
            if (!state.publish(roster)) return "changed";
            ok = true;
            return null;
        } finally {
            if (!ok) {
                state.discard();
                state.bypassTick = true;
            }
            state.syncing = false;
        }
    }
    private static boolean readPath(WorldState state, Roster roster, Mob mob, PathNavigation nav) {
        Path path = nav.getPath();
        if (path != null) {
            if (path.getClass() != Path.class || !((WorldState.Nodes)(Object)path).fpu$plainNodes()) return false;
            if (roster != null) roster.present[roster.count++] = nav;
        }
        project(state,mob,nav,path);
        return true;
    }

    private static void project(WorldState state, Mob mob, PathNavigation nav, Path path) {
        var index = state.index;
        if (path == null || path.isDone() || path.getNodeCount() == 0) {
            if (index != null) index.track(mob,nav,path,0,0,0,0,0);
            return;
        }
        var end = path.getEndNode();
        long remaining = (long)path.getNodeCount() - path.getNextNodeIndex();
        var projection = state.projection;
        if (end == null || remaining <= 0 || remaining > Integer.MAX_VALUE) {
            if (projection != null) projection.add(mob,0,0,0,0,-1);
            else index.global(mob,nav,path);
        } else if (projection != null) projection.add(mob,mob.getX(),mob.getZ(),end.x,end.z,(int)remaining);
        else index.track(mob,nav,path,mob.getX(),mob.getZ(),end.x,end.z,(int)remaining);
    }
    private Preflight() {}
}
