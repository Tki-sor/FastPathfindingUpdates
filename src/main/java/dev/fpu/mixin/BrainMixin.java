package dev.fpu.mixin;

import dev.fpu.hot.BehaviorOrder;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemorySlot;
import net.minecraft.world.entity.schedule.Activity;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Common behavior loops. The linker selects the matching memory implementation. */
@Mixin(value = Brain.class, remap = false)
abstract class BrainMixin<E extends LivingEntity> {
    @Shadow @Final private Map<Integer, Map<Activity, Set<BehaviorControl<? super E>>>> availableBehaviorsByPriority;
    @Shadow @Final private Set<Activity> activeActivities;
    @Shadow @Final private Map<MemoryModuleType<?>, MemorySlot<?>> memories;
    @Unique private BehaviorOrder<Activity, BehaviorControl<? super E>> fpu$order;
    @Unique private MemorySlot<?> fpu$jobSite;

    @Inject(method = "addActivity", at = @At("HEAD"), require = 1, allow = 1)
    private void fpu$register(CallbackInfo ci) { fpu$order = null; }

    @Inject(method = "removeAllBehaviors", at = @At("HEAD"), require = 1, allow = 1)
    private void fpu$clear(CallbackInfo ci) { fpu$order = null; }

    @Unique private BehaviorOrder<Activity, BehaviorControl<? super E>> fpu$ordered() {
        var rows = fpu$order;
        if (rows == null) fpu$order = rows = new BehaviorOrder<>(availableBehaviorsByPriority);
        return rows;
    }

    /**
     * @author FPU
     * @reason Avoid allocating three layers of iterators every tick. Return
     * a fresh snapshot, including inactive activities and repeated controls.
     */
    @Overwrite
    public List<BehaviorControl<? super E>> getRunningBehaviors() {
        List<BehaviorControl<? super E>> running = new ObjectArrayList<>();
        var order = fpu$ordered();
        for (int i = 0; i < order.size(); i++) {
            var control = order.behavior(i);
            if (control.getStatus() == Behavior.Status.RUNNING) running.add(control);
        }
        return running;
    }

    /**
     * @author FPU
     * @reason Traverse the same groups in registration map order, checking the
     * activity once per group and the current status before every start.
     */
    @Overwrite
    private void startEachNonRunningBehavior(ServerLevel level, E owner) {
        long now = level.getGameTime();
        var order = fpu$ordered();
        int begin = 0;
        for (int group = 0; group < order.groups(); group++) {
            int end = order.end(group);
            if (activeActivities.contains(order.activity(group))) {
                for (int i = begin; i < end; i++) {
                    var control = order.behavior(i);
                    if (control.getStatus() == Behavior.Status.STOPPED) control.tryStart(level, owner, now);
                }
            }
            begin = end;
        }
    }

    /**
     * @author FPU
     * @reason Nearby villagers repeatedly read one another's job site. The
     * private map only uses putIfAbsent. A registered slot is permanent, its
     * contents are live. Missing slots are looked up again on the next call.
     */
    @Overwrite
    @SuppressWarnings("unchecked")
    private <T> MemorySlot<T> getMemorySlotIfPresent(MemoryModuleType<T> type) {
        if (type != MemoryModuleType.JOB_SITE) return (MemorySlot<T>)memories.get(type);
        var slot = fpu$jobSite;
        if (slot == null) fpu$jobSite = slot = memories.get(type);
        return (MemorySlot<T>)slot;
    }
}
