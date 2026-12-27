package dev.fpu;

import java.util.Set;

/**
 * Names in the per-platform resource are binary names, including anonymous
 * classes. Use the game's defining loader as part of their identity. A
 * subclass, or even the same name defined by a child loader, is not audited.
 * This avoids loading unrelated navigation implementations during boot.
 */
final class ExactTypes extends ClassValue<Boolean> {
    private final Class<?> base;
    private final Set<String> names;

    ExactTypes(Class<?> base, Set<String> names) {
        this.base = base;
        this.names = Set.copyOf(names);
    }

    @Override protected Boolean computeValue(Class<?> type) {
        return type.getClassLoader() == base.getClassLoader()
                && names.contains(type.getName()) && base.isAssignableFrom(type);
    }
}
