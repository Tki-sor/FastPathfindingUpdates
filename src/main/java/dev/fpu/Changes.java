package dev.fpu;

/**
 * A token describes the interval since the last observed write. It holds no game
 * references. Unrelated writes (including a client world) can only shorten reuse.
 */
public final class Changes {
    public interface Watched {}
    private static volatile Object current, routes, members;

    /** A tracking or vehicle change invalidates every layer. */
    public static void invalidate() {
        if (members != null) members = null;
        invalidateRoutes();
    }

    /** Replacing a path preserves the order of verified navigations. */
    public static void invalidateRoutes() {
        if (routes != null) routes = null;
        invalidateGeometry();
    }

    /** Position and node edits never turn a null path reference into a path. */
    public static void invalidateGeometry() {
        if (current != null) current = null;
    }

    static Object membership() {
        Object result = members;
        if (result == null) members = result = new Object();
        return result;
    }

    static Object paths() {
        Object result = routes;
        if (result == null) routes = result = new Object();
        return result;
    }

    static boolean sameMembers(Object token) { return token != null && members == token; }
    static boolean samePaths(Object token) { return token != null && routes == token; }

    static Object token() {
        Object result = current;
        if (result == null) current = result = new Object();
        return result;
    }

    static boolean valid(Object token) {
        return token != null && token == current;
    }
    private Changes() {}
}
