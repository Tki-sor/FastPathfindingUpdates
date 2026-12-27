package dev.fpu;

import dev.fpu.index.NavigationIndex;
import dev.fpu.index.OrderedProjection;
import java.lang.ref.WeakReference;
import java.util.Collections;
import net.minecraft.world.entity.Mob;
import org.junit.Test;
import static org.junit.Assert.*;

public class WorldStateVerificationTest {
    @Test public void untrackingReleasesOnlyThisLevelsCachesAndPreservesOuterIterators() {
        var state = new WorldState();
        var other = new WorldState();
        var source = Collections.<Mob>singleton(null);
        var roster = new Roster(source, Changes.membership());
        assertTrue(state.publish(roster));
        assertTrue(other.publish(roster));
        state.disabled = true;
        state.serial = 123;
        state.projectionCapacity = 32;
        state.projection = new OrderedProjection<>(32, 16, 64);
        state.projection.add(null, 0, 0, 0, 0, 2);
        state.burst.bind(source, 1, 1, Changes.token());
        var plan = state.projection.plan(0, 0, 1, true);
        state.burst.putProjection(0, 0, 16, plan);
        var cell = plan.iterator();
        var column = state.burst.lookup(0, 0, 16, state.projection).iterator();
        assertTrue(state.burst.hasColumn());
        state.onMobUntracked();
        assertNull(state.roster);
        assertSame(roster, other.roster);
        assertNull(state.projection);
        assertEquals(0, state.projectionCapacity);
        assertNull(state.burst.find(0));
        assertFalse(state.burst.hasColumn());
        assertFalse(state.burst.matches(source, 1, 1));
        assertTrue(state.disabled);
        assertEquals(123, state.serial);
        assertNull(cell.next());
        assertNull(column.next());
        assertFalse(cell.hasNext());
        assertFalse(column.hasNext());
    }

    @Test public void reentrantRemovalDefersCleanupAndRejectsEvenRosterlessPublication() {
        var state = new WorldState();
        state.syncing = true;
        state.index = new NavigationIndex<>(16, 64, 1);
        var pending = state.index;
        state.onMobUntracked();
        state.onMobUntracked();
        assertSame(pending, state.index);
        assertFalse(state.publish(null));
        var roster = new Roster(Collections.emptySet(), Changes.membership());
        assertFalse(state.publish(roster));
        assertNull(state.roster);
        // Preflight's unsuccessful scan always runs discard in its finally block.
        state.discard();
        state.syncing = false;
        assertNull(state.index);
        assertTrue(state.publish(roster));
        assertSame(roster, state.roster);
        state.onMobUntracked();
        assertNull(state.roster);
    }

    @Test public void unwatchedProjectionDropsMembersAndKeepsItsCapacityForTheNextScan() {
        var state = new WorldState();
        state.projection = new OrderedProjection<>(32, 16, 64);
        state.projection.add(null, 0, 0, 0, 0, 2);
        var plan = state.projection.plan(0, 0, 1, true);
        var buffer = state.projection;
        state.releaseScratch();
        assertSame(buffer, state.projection);
        assertTrue(buffer.plan(0, 0, 1, true).isEmpty());
        assertEquals(1, plan.size());
    }

    @Test public void unwatchedLargeIndexCanBeCollectedEvenDuringAQuietWorld() throws Exception {
        var state = new WorldState();
        state.prepareIndex(false);
        var index = state.index;
        state.releaseScratch();
        assertNull(state.index);
        state.prepareIndex(false);
        assertSame(index, state.index);
        state.releaseScratch();
        var field = WorldState.class.getDeclaredField("scratch");
        field.setAccessible(true);
        ((WeakReference<?>)field.get(state)).clear(); // Deterministic simulation of GC.
        state.prepareIndex(false);
        assertNotSame(index, state.index);
        state.discard();
        assertNull(field.get(state));
        state.prepareIndex(true);
        assertNull(field.get(state));
        state.onMobUntracked();
        assertNull(state.index);
    }
}
