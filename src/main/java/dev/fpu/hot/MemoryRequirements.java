package dev.fpu.hot;

import com.google.common.collect.ImmutableMap;
import java.util.Map;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;

/** The entries are immutable. Their corresponding brain memories are live. */
public final class MemoryRequirements {
    private final ImmutableMap<?, ?> source;
    private final Object[] entries;

    private MemoryRequirements(ImmutableMap<?, ?> source) {
        this.source = source;
        this.entries = source.entrySet().toArray();
    }

    /** A null result leaves the entire original iterator loop in charge. */
    public static MemoryRequirements prepare(MemoryRequirements cached, Map<?, ?> source) {
        if (cached != null && source == cached.source) return cached;
        return source instanceof ImmutableMap<?, ?> immutable ? new MemoryRequirements(immutable) : null;
    }

    public boolean check(LivingEntity entity) {
        for (var raw : entries) {
            // Preserve the original casts, short circuit, and virtual calls even for a raw map.
            var entry = (Map.Entry<?, ?>) raw;
            var key = (MemoryModuleType<?>) entry.getKey();
            var status = (MemoryStatus) entry.getValue();
            if (!entity.getBrain().checkMemory(key, status)) return false;
        }
        return true;
    }
}
