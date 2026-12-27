package dev.fpu.mixin;

import dev.fpu.hot.LegacyJobSite;
import java.util.Map;
import java.util.Optional;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The 1.20.1 and 1.21.1 implementations of Brain store no permanent MemorySlot. */
@Mixin(value = Brain.class, remap = false)
abstract class LegacyMemoryMixin {
    @Unique private LegacyJobSite fpu$legacySite;

    @Unique private LegacyJobSite fpu$site() {
        if (fpu$legacySite == null) fpu$legacySite = new LegacyJobSite();
        return fpu$legacySite;
    }

    @Redirect(method = "getMemory", at = @At(value = "INVOKE",
            target = "Ljava/util/Map;get(Ljava/lang/Object;)Ljava/lang/Object;"), require = 1, allow = 1)
    private Object fpu$read(Map<?, ?> memories, Object key) {
        return key == MemoryModuleType.JOB_SITE ? fpu$site().read(memories,key) : memories.get(key);
    }

    // setMemoryInternal is also used by eraseMemory and expiry. The exact
    // put is after the empty-collection check, which can recurse.
    @Inject(method = "setMemoryInternal", at = @At(value = "INVOKE",
            target = "Ljava/util/Map;put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"),
            require = 1, allow = 1)
    private void fpu$write(MemoryModuleType<?> key, Optional<?> value, CallbackInfo ci) {
        if (fpu$legacySite != null && key == MemoryModuleType.JOB_SITE) fpu$legacySite.invalidate();
    }

    @Inject(method = "clearMemories", at = @At("HEAD"), require = 1, allow = 1)
    private void fpu$clearMemory(CallbackInfo ci) {
        if (fpu$legacySite != null) fpu$legacySite.invalidate();
    }

    @Inject(method = "getMemories", at = @At("HEAD"), require = 1, allow = 1)
    private void fpu$expose(CallbackInfoReturnable<Map<?, ?>> ci) { fpu$site().expose(); }
}
