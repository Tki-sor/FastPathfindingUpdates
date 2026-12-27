package dev.fpu.hot;

import java.util.*;

/**
 * One schedule per Brain. Cache only its registration order. Group boundaries
 * matter: a tryStart can change the active activities of a later group.
 */
public final class BehaviorOrder<K,T> {
    private final Object[] activities, behaviors;
    private final int[] ends;

    public BehaviorOrder(Map<Integer,Map<K,Set<T>>> priorities) {
        var keys = new ArrayList<K>();
        var rows = new ArrayList<T>();
        int groups = 0;
        for (var level : priorities.values()) groups += level.size();
        ends = new int[groups];
        // The audited inner HashMap iterates entrySet and values in the same
        // order. Never sort activities, merge groups or deduplicate rows.
        for (var level : priorities.values()) {
            for (var entry : level.entrySet()) {
                for (var behavior : entry.getValue()) rows.add(behavior);
                ends[keys.size()] = rows.size();
                keys.add(entry.getKey());
            }
        }
        activities = keys.toArray();
        behaviors = rows.toArray();
    }

    public int groups() { return ends.length; }
    public int end(int group) { return ends[group]; }
    public int size() { return behaviors.length; }
    @SuppressWarnings("unchecked")
    public K activity(int i) { return (K)activities[i]; }
    @SuppressWarnings("unchecked")
    public T behavior(int i) { return (T)behaviors[i]; }
}
