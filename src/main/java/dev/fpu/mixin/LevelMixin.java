package dev.fpu.mixin;

import dev.fpu.WorldState;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.*;

@Mixin(value = ServerLevel.class, remap = false)
abstract class LevelMixin implements WorldState.Access {
    @Unique private WorldState fpu$state;
    @Override public WorldState fpu$state() {
        if (fpu$state == null) fpu$state = new WorldState();
        return fpu$state;
    }
    @Override public void fpu$onMobUntracked() {
        if (fpu$state != null) fpu$state.onMobUntracked();
    }
}
