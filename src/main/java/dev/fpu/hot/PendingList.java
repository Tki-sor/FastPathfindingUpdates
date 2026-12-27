package dev.fpu.hot;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

/** The caller owns the only reference, local to this particular update. */
public final class PendingList {
    // Some intermediary stack maps use ObjectArrayList, others use List.
    // Accept either and return the concrete type to satisfy both frames.
    public static <T> ObjectArrayList<T> add(List<T> pending, T navigation) {
        if (pending == null) pending = new ObjectArrayList<>();
        pending.add(navigation);
        return (ObjectArrayList<T>)pending;
    }

    public static <T> Iterator<T> iterator(List<T> pending) {
        return pending == null ? Collections.emptyIterator() : pending.iterator();
    }

    private PendingList() {}
}
