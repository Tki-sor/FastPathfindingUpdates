package dev.fpu.mixin;

import dev.fpu.hot.ShapeDifference;
import net.minecraft.world.phys.shapes.DiscreteVoxelShape;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(value = VoxelShape.class, remap = false)
abstract class VoxelShapeMixin implements ShapeDifference.Access {
    @Shadow @Final protected DiscreteVoxelShape shape;
    @Override public DiscreteVoxelShape fpu$grid() { return shape; }
}
