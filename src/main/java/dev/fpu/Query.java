package dev.fpu;

import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;

/** One call frame, never shared between nested block updates. */
public final class Query {
    private final Set<Mob> original;
    private final BlockPos pos;
    private final WorldState state;
    private final int tick, size, world;
    private final long serial;
    private final boolean measured;
    private final StringBuilder trace;
    private final SpeciesCounts species;
    private boolean column;
    private long start, selected;
    private int checks, hits;
    private Shadow shadow;
    String reason = "observe";
    private int candidates;
    long maintenance, lookup, sort;
    boolean indexReused, planReused;
    boolean rosterReused, pathsReused;

    /** Only call injected for the default, uninstrumented active mode. */
    public static Iterator<Mob> fast(Set<Mob> original, ServerLevel level, BlockPos pos) {
        var server = level.getServer();
        if (!server.isSameThread()) return original.iterator();
        var state = ((WorldState.Access) level).fpu$state();
        int tick = server.getTickCount();
        List<Mob> plan = Preflight.cached(state,original,pos,tick);
        if (plan == null) plan = Preflight.select(state,original,pos,tick,null);
        if (plan == null) return original.iterator();
        return plan.isEmpty() ? Collections.emptyIterator() : plan.iterator();
    }

    public static Query open(Set<Mob> original, ServerLevel level, BlockPos pos) {
        var server = level.getServer();
        var state = server.isSameThread() ? ((WorldState.Access) level).fpu$state() : null;
        return new Query(original, pos, state, server.getTickCount());
    }

    private Query(Set<Mob> original, BlockPos pos, WorldState state, int tick) {
        this.original = original;
        this.pos = pos;
        this.state = state;
        this.tick = tick;
        world = System.identityHashCode(state);
        serial = state == null ? 0 : ++state.serial;
        measured = state != null && (Config.STATS || Config.TRACE || Config.MODE == Config.Mode.OBSERVE)
                && (serial - 1) % Config.SAMPLE == 0;
        trace = measured && Config.TRACE ? new StringBuilder() : null;
        species = measured && Config.SPECIES ? new SpeciesCounts() : null;
        size = measured ? original.size() : 0;
    }
    public Iterator<Mob> iterator() {
        candidates = size;
        List<Mob> plan = null;
        if (state != null && Config.MODE != Config.Mode.OBSERVE) {
            plan = Preflight.select(state,original,pos,tick,measured ? this : null);
            if (plan != null) {
                candidates = plan.size();
                column = state.burst.isColumn(plan);
                if (Config.MODE == Config.Mode.SHADOW) shadow = new Shadow(plan, state.projection != null,
                        state.roster != null && state.roster.owns(plan), column);
            }
        }
        if (measured) start = System.nanoTime();
        return plan != null && shadow == null ? plan.iterator() : original.iterator();
    }
    public static void checked(boolean hit, Query q, Mob mob, PathNavigation nav) {
        boolean planned = q.shadow == null || q.shadow.see(mob,nav,hit);
        if (q.measured) {
            q.checks++;
            if (hit) q.hits++;
            if (q.species != null) q.species.check(mob.getClass(),nav.getClass(),planned,hit);
            if (q.trace != null) q.trace.append(q.checks).append('@').append(System.identityHashCode(mob))
                    .append('/').append(System.identityHashCode(nav)).append(hit ? "+ " : "- ");
        }
    }
    public void selected() {
        if (shadow != null && !shadow.valid()) {
            state.disabled = true;
            state.discard();
            reason = "mismatch";
            shadow.dump(world,serial,tick,pos);
        }
        if (measured) selected = System.nanoTime();
    }
    public void finished() {
        if (!measured) return;
        long elapsed = System.nanoTime() - selected;
        String xyz = pos.getClass()==BlockPos.class || pos.getClass()==BlockPos.MutableBlockPos.class
                ? pos.getX()+","+pos.getY()+","+pos.getZ() : ",,";
        Diagnostics.query(tick+","+size+","+candidates+","+checks+","+hits+","+maintenance+","+lookup+","+sort
                    +","+(selected-start)+","+elapsed+","+reason+","+world+","+xyz+","+serial
                    +","+(rosterReused?1:0)+","+(pathsReused?1:0)+","+(indexReused?1:0)+","+(planReused?1:0)
                    +","+(column?1:0)+(species == null ? "" : ","+species),
                trace == null ? null : world+","+serial+","+tick+","+trace);
    }
}
