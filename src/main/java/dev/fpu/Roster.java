package dev.fpu;

import java.util.*;
import java.util.function.Function;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;

/**
 * Navigations are in the actual set's iteration order. Their final owner is
 * verified against the member before admission. Only usable in audited worlds.
 */
final class Roster {
    final PathNavigation[] ordered, present;
    int count;
    private final Set<Mob> source;
    private final Object membership;
    private Object routes;
    private List<Mob> presentPlan;

    Roster(Set<Mob> source, Object membership) {
        this.source = source;
        this.membership = membership;
        ordered = new PathNavigation[source.size()];
        present = new PathNavigation[source.size()];
    }

    boolean matches(Set<Mob> set, int size) {
        return source == set && ordered.length == size && Changes.sameMembers(membership);
    }

    boolean samePaths() { return Changes.samePaths(routes); }

    void beginPaths() {
        routes = null;
        presentPlan = null;
        Arrays.fill(present, 0, count, null);
        count = 0;
    }

    void bindPaths(Object token) { routes = token; }

    // Prefer a valid spatial plan. After repeated rebuilds the ordered non-null
    // paths can be cheaper than rebuilding again or scanning every mob.
    static boolean sparse(int count, int population, int refreshes, boolean bypass) {
        if (count == 0) return true;
        if (bypass || refreshes >= 3) return 2L * count <= population;
        return refreshes >= 2 && 4L * count <= population;
    }

    boolean canUsePresent(Set<Mob> set, int size, int refreshes, boolean bypass) {
        return sparse(count, size, refreshes, bypass) && matches(set, size) && samePaths();
    }

    boolean owns(List<Mob> plan) {
        return plan != null && presentPlan == plan;
    }

    List<Mob> presentSnapshot(Set<Mob> set, int size) {
        if (presentPlan == null) {
            if (!matches(set, size) || !samePaths()) return null;
            // Include finished and delayed paths. Neither movement nor a cursor
            // edit can activate a null path, and the real predicate runs afresh.
            presentPlan = copyPresent(present, count, nav -> ((WorldState.Navigation)nav).fpu$owner());
        }
        return matches(set, size) && samePaths() ? presentPlan : null;
    }

    // Never expose the mutable array to an outer iterator during nested updates.
    static <N,T> List<T> copyPresent(N[] slots, int count, Function<N,T> owner) {
        if (count == 0) return Collections.emptyList();
        var result = new ArrayList<T>(count);
        for (int i = 0; i < count; i++) result.add(owner.apply(slots[i]));
        return result;
    }
}
