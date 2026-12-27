package dev.fpu.mixin;

import org.spongepowered.asm.mixin.Mixin;

@Mixin(targets = "net.minecraft.server.level.ServerLevel$EntityCallbacks", remap = false)
abstract class CallbacksMixin {}
