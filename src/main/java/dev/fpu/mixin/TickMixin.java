package dev.fpu.mixin;

import dev.fpu.Diagnostics;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = MinecraftServer.class, remap = false)
abstract class TickMixin {
    @Unique private long fpu$start;
    @Inject(method = "tickServer(Ljava/util/function/BooleanSupplier;)V", at = @At("HEAD"), require = 1, allow = 1)
    private void fpu$start(CallbackInfo ci) { fpu$start = System.nanoTime(); }
    @Inject(method = "tickServer(Ljava/util/function/BooleanSupplier;)V", at = @At("RETURN"), require = 1)
    private void fpu$end(CallbackInfo ci) {
        Diagnostics.tick(((MinecraftServer)(Object)this).getTickCount(), System.nanoTime() - fpu$start);
    }
}
