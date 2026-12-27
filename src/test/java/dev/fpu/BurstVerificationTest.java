package dev.fpu;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.world.entity.Mob;
import org.junit.Test;
import static org.junit.Assert.*;

public final class BurstVerificationTest {
    /** Capture before the scan. Committing after another write must not legitimize old data. */
    private record Stamp(Object members, Object paths, Object geometry) {
        static Stamp beforeScan() {
            return new Stamp(Changes.membership(), Changes.paths(), Changes.token());
        }
    }

    /** No entities or navigation objects are constructed. Only set identity and capacity matter. */
    private static final class World {
        final Set<Mob> source = new HashSet<>();
        final Burst<Integer> burst = new Burst<>();
        Roster roster;

        World() {
            source.add(null);
        }

        void commit(Stamp before) {
            roster = new Roster(source, before.members);
            roster.bindPaths(before.paths);
            burst.bind(source, 11, source.size(), before.geometry);
            burst.put(7, List.of());
        }

        void expect(boolean members, boolean paths, boolean geometry) {
            assertEquals(members, roster.matches(source, source.size()));
            assertEquals(paths, roster.samePaths());
            assertEquals(geometry, burst.matches(source, 11, source.size()));
        }
    }

    @Test public void geometryPathAndMembershipWritesInvalidateOnlyDependentLayers() {
        Changes.invalidate();
        assertFalse(Changes.sameMembers(null));
        assertFalse(Changes.samePaths(null));
        assertFalse(Changes.valid(null));
        var world = new World();
        var before = Stamp.beforeScan();
        world.commit(before);
        world.expect(true, true, true);
        assertEquals(before, Stamp.beforeScan());

        Changes.invalidateGeometry();
        Changes.invalidateGeometry();
        world.expect(true, true, false);
        var moved = Stamp.beforeScan();
        assertSame(before.members, moved.members);
        assertSame(before.paths, moved.paths);
        assertNotSame(before.geometry, moved.geometry);
        world.expect(true, true, false);
        world.commit(moved);

        Changes.invalidateRoutes();
        world.expect(true, false, false);
        var replaced = Stamp.beforeScan();
        assertSame(moved.members, replaced.members);
        assertNotSame(moved.paths, replaced.paths);
        assertNotSame(moved.geometry, replaced.geometry);
        world.expect(true, false, false);
        world.commit(replaced);

        Changes.invalidate();
        world.expect(false, false, false);
        var transferred = Stamp.beforeScan();
        assertNotSame(replaced.members, transferred.members);
        assertNotSame(replaced.paths, transferred.paths);
        assertNotSame(replaced.geometry, transferred.geometry);
        world.expect(false, false, false);
        world.commit(transferred);
        world.expect(true, true, true);
    }

    @Test public void rosterReusesOnlyTheSameSourceAndResetsPresentSlots() {
        var world = new World();
        var before = Stamp.beforeScan();
        world.commit(before);
        var roster = world.roster;
        assertFalse(roster.matches(new HashSet<>(world.source), 1));
        assertFalse(roster.matches(world.source, 2));
        // A tick boundary expires the cell plan but leaves the stable roster available.
        assertFalse(world.burst.matches(world.source, 12, 1));
        assertTrue(roster.matches(world.source, 1));
        assertTrue(roster.samePaths());
        assertEquals(1, roster.ordered.length);
        assertEquals(1, roster.present.length);
        roster.count = 1;
        roster.beginPaths();
        assertEquals(0, roster.count);
        assertFalse(roster.samePaths());
        assertTrue(roster.matches(world.source, 1));
        Changes.invalidateRoutes();
        roster.bindPaths(before.paths);
        assertFalse(roster.samePaths());
        roster.bindPaths(Changes.paths());
        assertTrue(roster.samePaths());
        assertEquals(0, roster.count);
    }

    @Test public void interleavedWorldsCannotPublishAnExpiredScanOrReviveAnEmptyPlan() {
        var a = new World();
        var b = new World();
        Stamp first = Stamp.beforeScan();
        a.commit(first);
        b.commit(first);
        assertFalse(a.roster.matches(b.source, b.source.size()));
        assertFalse(a.burst.matches(b.source, 11, b.source.size()));

        // A reads its tokens, B writes and completes a fresh scan, A finishes late.
        Changes.invalidateGeometry();
        Stamp second = Stamp.beforeScan();
        b.commit(second);
        a.commit(first);
        a.expect(true, true, false);
        b.expect(true, true, true);

        Changes.invalidateRoutes();
        Stamp third = Stamp.beforeScan();
        a.commit(third);
        b.commit(second);
        a.expect(true, true, true);
        b.expect(true, false, false);

        Changes.invalidate();
        b.commit(Stamp.beforeScan());
        a.commit(third);
        a.expect(false, false, false);
        b.expect(true, true, true);
        // A changed member set invalidates both worlds even at unchanged size.
        Changes.invalidate();
        a.expect(false, false, false);
        b.expect(false, false, false);
    }

    @Test public void sparsePlansAreReservedForChurnUnlessAllPathsAreNull() {
        assertTrue(Roster.sparse(0, 96, 0, false));
        assertFalse(Roster.sparse(1, 96, 1, false));
        assertTrue(Roster.sparse(24, 96, 2, false));
        assertFalse(Roster.sparse(25, 96, 2, false));
        assertTrue(Roster.sparse(144, 288, 3, false));
        assertTrue(Roster.sparse(144, 288, 1, true));
        assertFalse(Roster.sparse(145, 288, 3, true));
    }

    @Test public void onlyGeometryChangesCanPreserveTheNonNullPathSnapshot() {
        var world = new World();
        world.commit(Stamp.beforeScan());
        var roster = world.roster;
        List<Mob> empty = roster.presentSnapshot(world.source, 1);
        assertTrue(empty.isEmpty());
        assertTrue(roster.owns(empty));
        Changes.invalidateGeometry();
        assertTrue(roster.canUsePresent(world.source, 1, 0, false));
        assertTrue(roster.canUsePresent(world.source, 1, 3, true));
        assertSame(empty, roster.presentSnapshot(world.source, 1));
        assertFalse(roster.canUsePresent(new HashSet<>(world.source), 1, 3, true));
        assertFalse(roster.canUsePresent(world.source, 2, 3, true));
        Changes.invalidateRoutes();
        assertFalse(roster.canUsePresent(world.source, 1, 3, true));
        assertNull(roster.presentSnapshot(world.source, 1));
        roster.beginPaths();
        assertFalse(roster.owns(empty));
        roster.bindPaths(Changes.paths());
        assertTrue(roster.canUsePresent(world.source, 1, 3, true));
        Changes.invalidate();
        assertFalse(roster.canUsePresent(world.source, 1, 3, true));
        assertNull(roster.presentSnapshot(world.source, 1));
    }

    @Test public void sparseSnapshotRetainsMemberIdentityAndOrderAcrossNestedRefreshes() {
        Object first = new String("same"), second = new String("same");
        Object[] slots = {second, first, new Object()};
        var snapshot = Roster.copyPresent(slots, 2, item -> item);
        var outer = snapshot.iterator();
        assertSame(second, outer.next());
        slots[0] = first;
        slots[1] = null;
        var inner = Roster.copyPresent(slots, 1, item -> item);
        assertEquals(1, inner.size());
        assertSame(first, inner.get(0));
        assertSame(first, outer.next());
        assertFalse(outer.hasNext());
    }

    @Test public void replayPreservesFinishedAndDistantNonNullPaths() {
        var rows = List.of(
                "tick,query,grid,cap,x,y,z,member,nav,path,mx,my,mz,ex,ey,ez,remaining,hit,plannedOrdinal,compact,presentOnly",
                "7,4,32,64,10,64,9,0,0,-1,0,64,0,0,0,0,0,false,-1,true,true",
                "7,4,32,64,10,64,9,1,1,2,400,64,0,410,64,0,12,false,0,true,true",
                "7,4,32,64,10,64,9,2,3,4,0,64,0,20,64,0,0,false,1,true,true",
                "7,4,32,64,10,64,9,3,5,6,0,64,0,20,64,0,12,true,2,true,true");
        assertEquals(new SnapshotReplay.Outcome(4,1,0), SnapshotReplay.replay(rows));
        var stale = new java.util.ArrayList<>(rows);
        stale.set(1, stale.get(1).replace("false,-1", "true,-1"));
        assertEquals(1, SnapshotReplay.replay(stale).differences());
        stale.set(1, rows.get(1).replace("true,true", "true,false"));
        assertThrows(IllegalArgumentException.class, () -> SnapshotReplay.replay(stale));
    }

    @Test public void equalSizeReplacementSameTickInvalidatesAllWorlds() {
        var a = new Burst<Integer>();
        var b = new Burst<Integer>();
        var original = List.of(12,14);
        var sameContents = new java.util.ArrayList<>(original);
        Object token = Changes.token();
        a.bind(original,11,2,token);
        b.bind(sameContents,11,2,token);
        assertTrue(a.matches(original,11,2));
        assertFalse(a.matches(sameContents,11,2));
        assertFalse(a.matches(original,12,2));
        assertFalse(a.matches(original,11,1));
        assertTrue(b.matches(sameContents,11,2));
        Changes.invalidate();
        Changes.invalidate();
        assertFalse(a.matches(original,11,2));
        assertFalse(b.matches(sameContents,11,2));
        Object after = Changes.token();
        assertNotSame(after,token);
        assertFalse(a.matches(original,11,2));
        assertFalse(Changes.valid(null));
        b.bind(sameContents,11,2,after);
        assertTrue(b.matches(sameContents,11,2));
        assertFalse(a.matches(original,11,2));
    }

    @Test public void evictionAndReentryCannotChangeAnOuterIterator() {
        var cache = new Burst<Integer>();
        var source = new Object();
        cache.bind(source,1,20,Changes.token());
        cache.put(-1L,List.of(7,5,8));
        var iterator = cache.find(-1L).iterator();
        assertEquals(7,(int)iterator.next());
        for (int i=0; i<4; i++) cache.put(i,List.of(i));
        assertNull(cache.find(-1L));
        for (int i=0; i<4; i++) assertEquals(List.of(i),cache.find(i));
        Changes.invalidate();
        cache.bind(source,1,20,Changes.token());
        for (int i=0; i<4; i++) assertNull(cache.find(i));
        cache.put(-1L,List.of());
        assertEquals(5,(int)iterator.next());
        assertEquals(8,(int)iterator.next());
        assertFalse(iterator.hasNext());
        cache.clear();
        assertFalse(cache.matches(source,1,20));
    }

    @Test public void keysRespectNegativeCellEdgesAndBothAxes() {
        assertEquals(Burst.cell(-32,-1,32),Burst.cell(-1,-32,32));
        assertNotEquals(Burst.cell(-33,-1,32),Burst.cell(-32,-1,32));
        assertNotEquals(Burst.cell(-1,-1,32),Burst.cell(-1,0,32));
        assertNotEquals(Burst.cell(0,-1,32),Burst.cell(-1,0,32));
        assertNotEquals(Burst.cell(Integer.MAX_VALUE,0,1),Burst.cell(Integer.MIN_VALUE,0,1));
    }
}
