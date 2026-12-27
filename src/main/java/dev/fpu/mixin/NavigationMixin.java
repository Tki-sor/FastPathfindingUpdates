package dev.fpu.mixin;

import dev.fpu.WorldState;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import org.spongepowered.asm.mixin.*;

@Mixin(value = PathNavigation.class, remap = false)
abstract class NavigationMixin implements WorldState.Navigation {
    @Shadow @Final protected Mob mob;
    @Override public Mob fpu$owner() { return mob; }
}
