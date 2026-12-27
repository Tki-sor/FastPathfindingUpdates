package dev.fpu.bootstrap;

import dev.fpu.Config;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.*;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.*;

public final class Plugin implements IMixinConfigPlugin {
    private final Properties symbols = new Properties();
    private boolean apply, reuse, brain, requirements, collisions, shapes, pending;
    @Override public void onLoad(String pkg) {
        try (var in = Objects.requireNonNull(Plugin.class.getResourceAsStream("/fpu-symbols.properties"))) {
            symbols.load(in);
        } catch (IOException e) { throw new UncheckedIOException(e); }
        apply = Config.MODE != Config.Mode.OFF && (Config.MODE == Config.Mode.OBSERVE || Config.INDEX);
        String reason = apply ? "" : "disabled by configuration";
        if (apply) {
            String conflict = conflict(symbols.getProperty("loader"));
            if (conflict != null) {
                apply = false;
                reason = "yielding navigation loop to " + conflict;
            }
        }
        reuse = apply && Config.MODE != Config.Mode.OBSERVE && ReusePolicy.allowed(symbols.getProperty("loader"));
        boolean verified = reuse && Config.MODE == Config.Mode.ACTIVE && !Config.BASELINE;
        brain = verified && Config.BRAIN;
        requirements = brain && Config.REQUIREMENTS;
        collisions = verified && Config.COLLISIONS;
        shapes = collisions && Config.SHAPES;
        pending = verified && Config.PENDING;
        System.out.println("[FPU] " + symbols.getProperty("target") + " mode=" + Config.MODE
                + " stats=" + Config.STATS + " reuse=" + reuse + (reason.isEmpty() ? "" : " " + reason)
                + " brain=" + brain + " collisions=" + collisions + " shapes=" + shapes
                + " columns=" + (reuse && !Config.BASELINE && Config.COLUMNS) + " requirements=" + requirements
                + " pending=" + pending);
    }
    private boolean legacyMemory() { return symbols.getProperty("target").contains("-1."); }
    private static String conflict(String loader) {
        boolean fabric = loader.equals("fabric");
        String api = fabric ? "net.fabricmc.loader.api.FabricLoader" :
            (loader.equals("forge") ? "net.minecraftforge" : "net.neoforged") + ".fml.loading.LoadingModList";
        try {
            Class<?> type = Class.forName(api);
            Object list = type.getMethod(fabric ? "getInstance" : "get").invoke(null);
            if (list == null) return "unavailable loader mod list";
            var lookup = type.getMethod(fabric ? "isModLoaded" : "getModFileById", String.class);
            for (String id : List.of("lithium", "canary", "radium", "pwt", "pwtcarpetaddition",
                    "pwt-carpet-addition", "pwt_carpet_addition", "vanadium")) {
                Object value = lookup.invoke(list, id);
                if (fabric ? Boolean.TRUE.equals(value) : value != null) return id;
            }
            return null;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("FPU cannot check mod compatibility using " + api, e);
        }
    }
    @Override public boolean shouldApplyMixin(String target, String name) {
        if (name.endsWith(".RequirementsMixin")) return requirements;
        if (name.endsWith(".LegacyMemoryMixin")) return brain && legacyMemory();
        if (name.endsWith(".BrainMixin") || name.endsWith(".CompetitorMixin")
                || name.endsWith(".GateBehaviorMixin")) return brain;
        if (name.endsWith(".VoxelShapeMixin")) return shapes;
        if (name.endsWith(".BlockCollisionsMixin")) return collisions;
        if (name.endsWith(".EntityMixin") || name.endsWith(".CallbacksMixin")) return reuse;
        if (name.endsWith(".PathMixin") || name.endsWith(".NavigationMixin"))
            return apply && Config.MODE != Config.Mode.OBSERVE;
        return name.endsWith(".TickMixin") ? Config.STATS : apply;
    }
    @Override public void postApply(String target, ClassNode node, String mixin, IMixinInfo info) {
        if (mixin.endsWith(".RequirementsMixin")) {
            System.out.println("[FPU] requirements anchors=" + RequirementsHooks.install(node,symbols));
        } else if (mixin.endsWith(".VoxelShapeMixin")) {
            System.out.println("[FPU] shape grid access installed");
        } else if (mixin.endsWith(".BlockCollisionsMixin")) {
            System.out.println("[FPU] collision anchors=" + CollisionHooks.install(node, symbols));
        } else if (mixin.endsWith(".LegacyMemoryMixin")) {
            System.out.println("[FPU] legacy job site lookup installed");
        } else if (mixin.endsWith(".BrainMixin")) {
            System.out.println("[FPU] behavior order installed");
        } else if (mixin.endsWith(".CompetitorMixin")) {
            System.out.println("[FPU] competitor anchors=" + CompetitorHooks.install(node, symbols));
        } else if (mixin.endsWith(".GateBehaviorMixin")) {
            System.out.println("[FPU] gate anchors=" + GateHooks.install(node, symbols));
        } else if (mixin.endsWith(".LevelMixin")) {
            if (shapes) System.out.println("[FPU] shape anchors=" + ShapeHooks.install(node,symbols));
            new LoopHooks(symbols).install(node, Config.MODE == Config.Mode.ACTIVE && !Config.STATS && !Config.TRACE);
            if (pending) System.out.println("[FPU] pending anchors=" + PendingHooks.install(node,symbols));
        } else if (reuse && !mixin.endsWith(".TickMixin")) {
            new MutationHooks(symbols).install(node);
        }
    }
    @Override public void preApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> mine, Set<String> other) {}
    @Override public List<String> getMixins() {
        var result = new ArrayList<String>();
        if (brain) result.addAll(List.of("BrainMixin", "CompetitorMixin", "GateBehaviorMixin"));
        if (requirements) result.add("RequirementsMixin");
        if (brain && legacyMemory()) result.add("LegacyMemoryMixin");
        if (collisions) result.add("BlockCollisionsMixin");
        if (shapes) result.add("VoxelShapeMixin");
        return result;
    }
}
