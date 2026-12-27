package dev.fpu.mixin;

import org.spongepowered.asm.mixin.Mixin;

@Mixin(targets = "net.minecraft.world.entity.ai.behavior.PoiCompetitorScan", remap = false)
abstract class CompetitorMixin {}
