package dev.fpu;

import java.util.Locale;

public final class Config {
    public enum Mode { OFF, OBSERVE, SHADOW, ACTIVE }
    public static final boolean ENABLED = flag("enabled", true);
    public static final Mode MODE = ENABLED ? Mode.valueOf(property("mode", "active").toUpperCase(Locale.ROOT)) : Mode.OFF;
    public static final boolean INDEX = flag("index", true);
    public static final boolean BRAIN = flag("brain", true);
    public static final boolean REQUIREMENTS = flag("requirements", true);
    public static final boolean COLLISIONS = flag("collisions", true);
    public static final boolean SHAPES = flag("shapes", true);
    public static final boolean PENDING = flag("pending", true);
    public static final boolean COLUMNS = flag("columns", true);
    public static final boolean BASELINE = flag("baseline", false);
    public static final boolean STATS = ENABLED && flag("stats", false);
    public static final boolean SPECIES = STATS && flag("species", false);
    public static final boolean TRACE = flag("trace", MODE == Mode.OBSERVE && !STATS);
    public static final int GRID = number("grid", 32, 1, 4096);
    public static final int CAP = number("maxBuckets", 64, 1, 4096);
    public static final int MIN = number("threshold", 32, 0, 1000000);
    public static final int SAMPLE = number("sampleRate", 1, 1, Integer.MAX_VALUE);

    private static String property(String name, String fallback) {
        return System.getProperty("fpu." + name, fallback).trim();
    }
    private static boolean flag(String name, boolean fallback) {
        return switch (property(name, Boolean.toString(fallback)).toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Invalid fpu." + name);
        };
    }
    private static int number(String key, int fallback, int min, int max) {
        int result = Integer.parseInt(property(key, ""+fallback));
        if (result < min || result > max) throw new IllegalArgumentException("Invalid fpu." + key);
        return result;
    }
    private Config() {}
}
