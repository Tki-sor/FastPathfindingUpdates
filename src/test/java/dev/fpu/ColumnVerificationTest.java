package dev.fpu;

import dev.fpu.index.OrderedProjection;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.Test;
import static org.junit.Assert.*;

public final class ColumnVerificationTest {
    private static final int GRID = 32;

    @Test public void consecutiveQueriesNarrowOnlyTheirOwnColumn() {
        var p = new OrderedProjection<String>(8, GRID, 64);
        p.add("left",1,1,0,0,1);
        p.add("right",21,1,20,0,1);
        var burst = new Burst<String>();
        var source = new Object();
        burst.bind(source, 4, 8, Changes.token());
        assertNull(burst.lookup(0,0,GRID,p));
        var both = p.plan(0,0,8,false);
        assertEquals(List.of("left","right"), both);
        burst.putProjection(0,0,GRID,both);
        assertFalse(burst.hasColumn());
        var left = burst.lookup(0,0,GRID,p);
        assertEquals(List.of("left"),left);
        assertTrue(burst.isColumn(left));
        assertSame(left,burst.lookup(0,0,GRID,p));
        // Same coarse cell, but another X or Z must not use the previous subset.
        assertSame(both,burst.lookup(20,0,GRID,p));
        assertFalse(burst.hasColumn());
        assertEquals(List.of("right"),burst.lookup(20,0,GRID,p));
        assertSame(both,burst.lookup(20,15,GRID,p));
        var empty = burst.lookup(20,15,GRID,p);
        assertTrue(empty.isEmpty());
        assertTrue(burst.isColumn(empty));
        assertSame(empty,burst.lookup(20,15,GRID,p));
        assertSame(both,burst.lookup(0,0,GRID,p));
        assertSame(both,burst.lookup(0,0,GRID,null));
        assertFalse(burst.hasColumn());
        assertSame(both,burst.lookup(0,0,GRID,p));
        assertNull(burst.lookup(-1,0,GRID,p));
        assertSame(both,burst.lookup(0,0,GRID,p));
    }

    @Test public void sweepOfDistinctBlocksReusesOnlyTheCellList() {
        var p = new OrderedProjection<Integer>(8, GRID, 64);
        p.add(7,-1,-1,-2,-2,4);
        var burst = new Burst<Integer>();
        burst.bind(new Object(),5,8,Changes.token());
        var cell = p.plan(-32,-1,8,false);
        burst.putProjection(-32,-1,GRID,cell);
        for (int i=1; i<1024; i++) {
            assertSame(cell,burst.lookup(-32 + i%32, -1 - i/32,GRID,p));
            assertFalse(burst.hasColumn());
        }
        burst.forgetColumn();
        assertSame(cell,burst.lookup(-1,-32,GRID,p));
        assertTrue(burst.lookup(-1,-32,GRID,p).isEmpty());
        assertNull(burst.lookup(0,-32,GRID,p));
        var next = p.plan(0,-32,8,false);
        burst.putProjection(0,-32,GRID,next);
        assertSame(cell,burst.lookup(-1,-32,GRID,p));
        assertSame(next,burst.lookup(0,-32,GRID,p));
    }

    @Test public void everyWriteAndTickChangeExpiresAnEmptyColumn() {
        for (Runnable mutation : List.<Runnable>of(Changes::invalidateGeometry, Changes::invalidateRoutes,
                Changes::invalidate)) {
            var p = new OrderedProjection<Integer>(8, GRID, 64);
            p.add(1,17,17,16,16,1);
            var burst = new Burst<Integer>();
            Object source = new Object();
            burst.bind(source,5,8,Changes.token());
            burst.putProjection(0,0,GRID,p.plan(0,0,8,false));
            assertTrue(burst.lookup(0,0,GRID,p).isEmpty());
            assertTrue(burst.matches(source,5,8));
            assertFalse(burst.matches(source,6,8));
            assertFalse(burst.matches(source,5,9));
            assertFalse(burst.matches(new Object(),5,8));
            mutation.run();
            assertFalse(burst.matches(source,5,8));
            burst.bind(source,5,8,Changes.token());
            p.reset();
            p.add(2,1,1,0,0,1);
            assertFalse(burst.hasColumn());
            assertNull(burst.lookup(0,0,GRID,p));
            burst.putProjection(0,0,GRID,p.plan(0,0,8,false));
            assertEquals(List.of(2),burst.lookup(0,0,GRID,p));
        }
    }

    @Test public void equalityVerticalSeparationGlobalAndIdentityRemainConservative() {
        var p = new OrderedProjection<Object>(10, GRID, 64);
        Object first = new String("equal"), second = new String("equal");
        p.add(first,1,1,0,0,1);
        p.add("outside",3,3,0,0,1); // square touches (0.5,0.5), disc does not
        p.add(second,7,9,0,0,5); // equality at (3,4)
        p.add("done",1,1,0,0,0);
        p.add("unknown",0,0,0,0,-1);
        p.add("far",Integer.MIN_VALUE,0,Integer.MIN_VALUE,0,Integer.MAX_VALUE);
        p.add("nonfinite",Double.NaN,Double.POSITIVE_INFINITY,0,0,1);
        var plan = p.column(0,0);
        assertEquals(5,plan.size());
        assertSame(first,plan.get(0));
        assertSame(second,plan.get(1));
        assertEquals(List.of("unknown","far","nonfinite"),plan.subList(2,5));
        var outer = plan.iterator();
        assertSame(first,outer.next());
        p.reset();
        p.add("nested",1,1,0,0,1);
        assertEquals(List.of("nested"),p.column(0,0));
        assertSame(second,outer.next());
        assertEquals("unknown",outer.next());
    }

    @Test public void randomColumnsContainEveryThreeDimensionalHitInOriginalOrder() {
        var rnd = new Random(0x46505506L);
        for (int grid : new int[]{1,16,32,64,4096}) {
            var p = new OrderedProjection<Integer>(32,grid,64);
            for (int step=0; step<625; step++) {
                p.reset();
                int x = rnd.nextInt(), z = rnd.nextInt();
                if (step%10==0) x = Integer.MIN_VALUE;
                if (step%11==0) z = Integer.MAX_VALUE;
                var expected = new ArrayList<Integer>();
                for (int i=0; i<32; i++) {
                    double mx = (double)x + rnd.nextDouble()*128 - 64;
                    double mz = (double)z + rnd.nextDouble()*128 - 64;
                    int r = 1 + rnd.nextInt(48);
                    p.add(i,mx,mz,x,z,r);
                    double dx = x + 0.5 - (mx+x)/2, dz = z + 0.5 - (mz+z)/2;
                    double dy = rnd.nextInt(17) - 8;
                    if (dx*dx + dy*dy + dz*dz < (double)r*r) expected.add(i);
                }
                var coarse = p.plan(x,z,32,true);
                var narrow = p.column(x,z);
                assertTrue(narrow.containsAll(expected));
                assertTrue(coarse.containsAll(narrow));
                for (int i=1; i<narrow.size(); i++) assertTrue(narrow.get(i-1)<narrow.get(i));
            }
        }
    }

    @Test public void replayDistinguishesColumnAndWholeCellPlans() {
        var rows = List.of(
                "tick,query,grid,cap,x,y,z,member,nav,path,mx,my,mz,ex,ey,ez,remaining,hit,plannedOrdinal,compact,presentOnly,column",
                "4,3,32,64,0,0,0,0,1,1,1,200,1,0,200,0,1,false,0,true,false,true",
                "4,3,32,64,0,0,0,1,2,2,17,0,17,16,0,16,1,false,-1,true,false,true",
                "4,3,32,64,0,0,0,2,3,3,1,0,1,0,0,0,1,true,1,true,false,true");
        assertEquals(new SnapshotReplay.Outcome(3,1,0),SnapshotReplay.replay(rows));
        var wrong = rows.stream().map(s->s.replace("true,false,true","true,false,false")).toList();
        assertEquals(2,SnapshotReplay.replay(wrong).differences());
        var bad = rows.stream().map(s->s.replace("true,false,true","true,true,true")).toList();
        assertThrows(IllegalArgumentException.class,()->SnapshotReplay.replay(bad));
        var missing = new ArrayList<>(rows);
        missing.set(2,missing.get(2).replace("false,-1","true,-1"));
        assertEquals(new SnapshotReplay.Outcome(3,2,1),SnapshotReplay.replay(missing));
    }
}
