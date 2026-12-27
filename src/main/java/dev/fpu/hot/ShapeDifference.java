package dev.fpu.hot;

import net.minecraft.world.phys.shapes.BitSetDiscreteVoxelShape;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.CubeVoxelShape;
import net.minecraft.world.phys.shapes.DiscreteVoxelShape;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Exact NOT_SAME for small regular grids, local to the block-update call site. */
public final class ShapeDifference {
    public interface Access { DiscreteVoxelShape fpu$grid(); }

    static final int FALLBACK = -1, SAME = 0, DIFFERENT = 1;

    public static boolean test(VoxelShape left, VoxelShape right, BooleanOp op) {
        if (op == BooleanOp.NOT_SAME && left != right
                && left instanceof CubeVoxelShape && right instanceof CubeVoxelShape) {
            int result = compare(((Access)left).fpu$grid(), ((Access)right).fpu$grid());
            if (result != FALLBACK) return result == DIFFERENT;
        }
        return Shapes.joinIsNotEmpty(left, right, op);
    }

    private static boolean regular(int n) {
        return n > 0 && n <= 8 && (n & (n - 1)) == 0;
    }

    // CubeVoxelShape.getCoords returns CubePointRange on all three axes.
    // For powers of two the per-axis LCM is the larger dimension. When the
    // product is <= 256 every prefix fits the game's DiscreteCubeMerger limit.
    // That merger uses integer division by LCM/inputSize, exactly the shifts
    // below. Offset/irregular lists and the epsilon-based merger stay vanilla.
    static int compare(DiscreteVoxelShape a, DiscreteVoxelShape b) {
        if (!(a instanceof BitSetDiscreteVoxelShape && b instanceof BitSetDiscreteVoxelShape))
            return FALLBACK;
        int ax = a.getXSize(), ay = a.getYSize(), az = a.getZSize();
        int bx = b.getXSize(), by = b.getYSize(), bz = b.getZSize();
        if (!regular(ax) || !regular(ay) || !regular(az)
                || !regular(bx) || !regular(by) || !regular(bz)) return FALLBACK;
        int x = Math.max(ax,bx), y = Math.max(ay,by), z = Math.max(az,bz);
        int volume = x * y * z;
        if (volume > 256) return FALLBACK;

        // Two cheap witnesses, including a full cube versus a thinner shape.
        // A match here says nothing about the interior. Read the live grids
        // on every invocation, including when the same shape pair recurs.
        if (a.isFull(0,0,0) != b.isFull(0,0,0)) return DIFFERENT;
        if (volume == 1) return SAME;
        if (a.isFull(ax-1,ay-1,az-1) != b.isFull(bx-1,by-1,bz-1)) return DIFFERENT;
        if (volume == 2) return SAME;
        return interior(a,b,x,y,z,volume);
    }

    private static int interior(DiscreteVoxelShape a, DiscreteVoxelShape b,
                                int x, int y, int z, int volume) {
        int sx = Integer.numberOfTrailingZeros(x);
        int sy = Integer.numberOfTrailingZeros(y);
        int sz = Integer.numberOfTrailingZeros(z);
        int ax = sx - Integer.numberOfTrailingZeros(a.getXSize());
        int ay = sy - Integer.numberOfTrailingZeros(a.getYSize());
        int az = sz - Integer.numberOfTrailingZeros(a.getZSize());
        int bx = sx - Integer.numberOfTrailingZeros(b.getXSize());
        int by = sy - Integer.numberOfTrailingZeros(b.getYSize());
        int bz = sz - Integer.numberOfTrailingZeros(b.getZSize());
        for (int i=1; i<volume-1; i++) {
            int ix = i >>> (sy+sz);
            int iy = (i >>> sz) & (y-1);
            int iz = i & (z-1);
            if (a.isFull(ix >>> ax, iy >>> ay, iz >>> az)
                    != b.isFull(ix >>> bx, iy >>> by, iz >>> bz)) return DIFFERENT;
        }
        return SAME;
    }

    private ShapeDifference() {}
}
