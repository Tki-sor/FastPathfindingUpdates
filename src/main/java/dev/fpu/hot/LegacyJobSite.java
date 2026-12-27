package dev.fpu.hot;

import java.util.Map;

/**
 * In 1.x the map stores replaceable Optional wrappers. Cache the actual wrapper
 * only between writes. The game still unwraps the ExpirableValue every time.
 */
public final class LegacyJobSite {
    private Object wrapper;
    private boolean exposed;

    public Object read(Map<?, ?> memories, Object key) {
        if (exposed) return memories.get(key);
        if (wrapper == null) wrapper = memories.get(key);
        return wrapper;
    }

    public void invalidate() { wrapper = null; }

    /** A caller retaining the map can edit it again at any later time. */
    public void expose() {
        exposed = true;
        invalidate();
    }
}
