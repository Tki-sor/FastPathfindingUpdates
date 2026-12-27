package dev.fpu;

import dev.fpu.index.NavigationIndex;
import dev.fpu.index.OrderedProjection;
import java.lang.ref.WeakReference;
import net.minecraft.world.entity.Mob;

public final class WorldState {
    public interface Access {
        WorldState fpu$state();
        void fpu$onMobUntracked();
    }
    public interface Navigation { Mob fpu$owner(); }
    public interface Nodes { boolean fpu$plainNodes(); }
    NavigationIndex<Mob> index;
    private WeakReference<NavigationIndex<Mob>> scratch;
    OrderedProjection<Mob> projection;
    Roster roster;
    final Burst<Mob> burst = new Burst<>();
    int lastTick, refreshes, projectionCapacity;
    boolean seenTick, bypassTick;
    boolean disabled, syncing;
    private boolean releasePending;
    long serial;

    public void onMobUntracked() {
        // During a rebuild, the outer scan still owns the buffers. It must
        // abandon them in its finally block, even for a rosterless scan.
        if (syncing) releasePending = true;
        else discard();
    }

    boolean publish(Roster roster) {
        if (releasePending) return false;
        this.roster = roster;
        return true;
    }

    void prepareIndex(boolean watched) {
        projection = null;
        projectionCapacity = 0;
        if (index != null) return;
        // Without removal callbacks, never keep members alive between calls.
        // A surviving index still goes through a full ordered beginSync pass.
        if (scratch != null) index = scratch.get();
        if (index == null) {
            index = new NavigationIndex<>(Config.GRID, Config.CAP, Config.MIN);
            if (!watched) scratch = new WeakReference<>(index);
        }
    }

    void releaseScratch() {
        index = null;
        if (projection != null) projection.reset();
    }

    void discard() {
        releasePending = false;
        burst.clear();
        roster = null;
        index = null;
        scratch = null;
        projection = null;
        projectionCapacity = 0;
    }
}
