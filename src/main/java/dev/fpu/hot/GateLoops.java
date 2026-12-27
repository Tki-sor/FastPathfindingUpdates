package dev.fpu.hot;

import java.util.function.Consumer;
import java.util.function.Predicate;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.GateBehavior.RunningPolicy;
import net.minecraft.world.entity.ai.behavior.ShufflingList;

/** ShufflingList.iterator() visits the same weighted entries as stream(), in current order. */
public final class GateLoops {
    private GateLoops() {}

    /** OrderPolicy has already shuffled the entries. Recheck status after every start. */
    public static <E extends LivingEntity> void start(RunningPolicy policy,
            ShufflingList<BehaviorControl<? super E>> behaviors, ServerLevel level, E owner, long time) {
        boolean first = policy == RunningPolicy.RUN_ONE;
        if ((!first && policy != RunningPolicy.TRY_ALL) || behaviors.getClass() != ShufflingList.class) {
            policy.apply(behaviors.stream(), level, owner, time);
            return;
        }
        // Keep iterator() linked through its JDK interface in every game namespace.
        Iterable<BehaviorControl<? super E>> ordered = behaviors;
        for (var child : ordered) {
            if (child.getStatus() == Behavior.Status.STOPPED && child.tryStart(level, owner, time) && first)
                return;
        }
    }

    public static <T> void forEach(Iterable<T> behaviors, Predicate<T> running, Consumer<T> action) {
        for (T behavior : behaviors) {
            if (running.test(behavior)) action.accept(behavior);
        }
    }

    // A later tick may stop or restart an earlier child. Always test again in a fresh pass.
    public static <T> boolean noneMatch(Iterable<T> behaviors, Predicate<T> running) {
        for (T behavior : behaviors) {
            if (running.test(behavior)) return false;
        }
        return true;
    }
}
