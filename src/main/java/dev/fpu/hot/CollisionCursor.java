package dev.fpu.hot;

import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Owned by exactly one BlockCollisions iterator, including its lazy box shape. */
public final class CollisionCursor {
    private final int originX, originY, originZ;
    private final int width, height, depth, end;
    private final boolean unusual;
    private int index, x, y, z;
    private int rowEdges = 2;
    private VoxelShape shape;

    public CollisionCursor(int x0, int y0, int z0, int x1, int y1, int z1) {
        originX = x0;
        originY = y0;
        originZ = z0;
        width = x1 - x0 + 1;
        height = y1 - y0 + 1;
        depth = z1 - z0 + 1;
        // Match the game's int product, even for overflow and empty ranges.
        end = width * height * depth;
        unusual = width <= 0 || height <= 0 || depth <= 0 || end < 0;
    }

    public boolean advance() {
        if (index == end) return false;
        if (unusual) return advanceByIndex();
        if (index++ != 0 && ++x == width) {
            x = 0;
            if (++y == height) {
                y = 0;
                z++;
            }
            rowEdges = edge(y, height) + edge(z, depth);
        }
        return true;
    }

    private boolean advanceByIndex() {
        int row = index / width;
        x = index % width;
        y = row % height;
        z = row / height;
        rowEdges = edge(y, height) + edge(z, depth);
        index++;
        return true;
    }

    private static int edge(int position, int length) {
        return position == 0 || position == length - 1 ? 1 : 0;
    }

    public int nextX() { return originX + x; }
    public int nextY() { return originY + y; }
    public int nextZ() { return originZ + z; }
    public int getNextType() { return rowEdges + edge(x, width); }

    // The iterator supplies the same immutable AABB on every access. Full blocks
    // use AABB.intersects, and empty shapes never reach the exact join.
    public VoxelShape entityShape(AABB box) {
        if (shape == null) shape = Shapes.create(box);
        return shape;
    }
}
