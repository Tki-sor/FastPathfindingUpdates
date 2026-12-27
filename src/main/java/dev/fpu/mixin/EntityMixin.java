package dev.fpu.mixin;

import dev.fpu.Changes;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(value = Entity.class, remap = false)
abstract class EntityMixin implements Changes.Watched {}
