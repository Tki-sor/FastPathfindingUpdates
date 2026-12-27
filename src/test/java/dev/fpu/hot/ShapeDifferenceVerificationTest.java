package dev.fpu.hot;

import java.lang.reflect.Constructor;
import java.util.Random;
import net.minecraft.world.phys.shapes.BitSetDiscreteVoxelShape;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.CubeVoxelShape;
import net.minecraft.world.phys.shapes.DiscreteVoxelShape;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.SubShape;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.junit.BeforeClass;
import org.junit.Test;
import static org.junit.Assert.*;

public final class ShapeDifferenceVerificationTest {
    private static Constructor<CubeVoxelShape> cube;

    @BeforeClass public static void cubeConstructor() throws ReflectiveOperationException {
        cube = CubeVoxelShape.class.getDeclaredConstructor(DiscreteVoxelShape.class);
        cube.setAccessible(true);
    }

    private static BitSetDiscreteVoxelShape randomGrid(Random random, int x, int y, int z) {
        var grid = new BitSetDiscreteVoxelShape(x,y,z);
        for (int i=0; i<x; i++) for (int j=0; j<y; j++) for (int k=0; k<z; k++)
            if (random.nextBoolean()) grid.fill(i,j,k);
        return grid;
    }

    private static void compare(DiscreteVoxelShape a, DiscreteVoxelShape b) throws ReflectiveOperationException {
        int actual = ShapeDifference.compare(a,b);
        assertNotEquals(ShapeDifference.FALLBACK,actual);
        boolean expected = Shapes.joinIsNotEmpty(cube.newInstance(a),cube.newInstance(b),BooleanOp.NOT_SAME);
        assertEquals(expected,actual == ShapeDifference.DIFFERENT);
    }

    @Test public void allSupportedGridPairsMatchTheIntegerMerger() throws ReflectiveOperationException {
        var random = new Random(20261226);
        int verified = 0, deferred = 0;
        for (int dims=0; dims<4096; dims++) {
            int ax = 1 << (dims & 3), ay = 1 << (dims >> 2 & 3), az = 1 << (dims >> 4 & 3);
            int bx = 1 << (dims >> 6 & 3), by = 1 << (dims >> 8 & 3), bz = 1 << (dims >> 10 & 3);
            var a = randomGrid(random,ax,ay,az);
            var b = randomGrid(random,bx,by,bz);
            if (Math.max(ax,bx)*Math.max(ay,by)*Math.max(az,bz) <= 256) {
                compare(a,b);
                // Matching corners force the interior comparison.
                a.fill(0,0,0);
                b.fill(0,0,0);
                a.fill(ax-1,ay-1,az-1);
                b.fill(bx-1,by-1,bz-1);
                compare(a,b);
                verified++;
            } else {
                assertEquals(ShapeDifference.FALLBACK,ShapeDifference.compare(a,b));
                deferred++;
            }
        }
        assertEquals(4096-7*7*7,verified);
        assertEquals(7*7*7,deferred);
    }

    @Test public void sameSolidAtDifferentScalesAndEverySingleMissingCell() throws ReflectiveOperationException {
        var unit = new BitSetDiscreteVoxelShape(1,1,1);
        var refined = new BitSetDiscreteVoxelShape(8,4,8);
        compare(unit,refined);
        unit.fill(0,0,0);
        for (int missing=0; missing<256; missing++) {
            refined = new BitSetDiscreteVoxelShape(8,4,8);
            for (int i=0; i<256; i++) if (i!=missing) refined.fill(i>>5,i>>3&3,i&7);
            compare(unit,refined);
            compare(refined,unit);
            assertEquals(ShapeDifference.DIFFERENT,ShapeDifference.compare(unit,refined));
            refined.fill(missing>>5,missing>>3&3,missing&7);
            compare(unit,refined);
            assertEquals(ShapeDifference.SAME,ShapeDifference.compare(unit,refined));
        }
    }

    @Test public void equalBoundsAndVolumeCanHideDifferentInteriorOccupancy() throws ReflectiveOperationException {
        var a = new BitSetDiscreteVoxelShape(4,4,4);
        var b = new BitSetDiscreteVoxelShape(4,4,4);
        for (var grid : new DiscreteVoxelShape[]{a,b}) {
            grid.fill(0,0,0);
            grid.fill(3,3,3);
        }
        a.fill(1,2,2);
        b.fill(2,1,2);
        compare(a,b);
        assertEquals(ShapeDifference.DIFFERENT,ShapeDifference.compare(a,b));
        a.fill(2,1,2);
        b.fill(1,2,2);
        compare(a,b);
        assertEquals(ShapeDifference.SAME,ShapeDifference.compare(a,b));
    }

    @Test public void changesAtBothEndsOfEveryAxisAreVisible() throws ReflectiveOperationException {
        var unit = new BitSetDiscreteVoxelShape(1,1,1);
        unit.fill(0,0,0);
        for (int axis=0; axis<3; axis++) for (int side=0; side<2; side++) {
            var slab = new BitSetDiscreteVoxelShape(axis==0?2:1,axis==1?2:1,axis==2?2:1);
            slab.fill(axis==0?side:0,axis==1?side:0,axis==2?side:0);
            compare(unit,slab);
            compare(slab,unit);
            assertEquals(ShapeDifference.DIFFERENT,ShapeDifference.compare(slab,unit));
        }
    }

    @Test public void nonuniformAndUnsupportedInputsUseVanilla() throws Exception {
        var one = new BitSetDiscreteVoxelShape(1,1,1);
        for (int x : new int[]{0,3,5,6,7,9,16,128}) {
            var unusual = new BitSetDiscreteVoxelShape(x,1,1);
            assertEquals(ShapeDifference.FALLBACK,ShapeDifference.compare(one,unusual));
            assertEquals(ShapeDifference.FALLBACK,ShapeDifference.compare(unusual,one));
        }
        var ctor = SubShape.class.getDeclaredConstructor(DiscreteVoxelShape.class,
                int.class,int.class,int.class,int.class,int.class,int.class);
        ctor.setAccessible(true);
        var slice = ctor.newInstance(one,0,0,0,1,1,1);
        assertEquals(ShapeDifference.FALLBACK,ShapeDifference.compare(one,slice));
        assertEquals(ShapeDifference.FALLBACK,ShapeDifference.compare(slice,one));
        for (var shape : new VoxelShape[]{ Shapes.empty(), Shapes.block(), Shapes.block().move(-16.0,0.5,16.0),
                Shapes.box(0.123456,0,0,1,1,1), Shapes.box(0,-1.0e-8,0,1,1,2) }) {
            for (var op : new BooleanOp[]{BooleanOp.NOT_SAME,BooleanOp.AND,BooleanOp.OR}) {
                assertEquals(Shapes.joinIsNotEmpty(shape,Shapes.block(),op),
                        ShapeDifference.test(shape,Shapes.block(),op));
                assertEquals(Shapes.joinIsNotEmpty(Shapes.block(),shape,op),
                        ShapeDifference.test(Shapes.block(),shape,op));
            }
        }
        VoxelShape slab = Shapes.box(0,0.5,0,1,1,1);
        assertTrue(ShapeDifference.test(slab,Shapes.block(),BooleanOp.AND));
        assertThrows(IllegalArgumentException.class,
                () -> ShapeDifference.test(slab,Shapes.block(),(left,right) -> true));
    }
}
