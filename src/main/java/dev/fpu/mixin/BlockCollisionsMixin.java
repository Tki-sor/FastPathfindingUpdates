package dev.fpu.mixin;

import net.minecraft.world.level.BlockCollisions;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(value = BlockCollisions.class, remap = false)
abstract class BlockCollisionsMixin {}
