package dev.fpu;

import java.io.*;
import java.nio.file.*;
import static java.nio.file.StandardOpenOption.*;

/** Loaded lazily. Nothing is retained from a world, mob or path. */
public final class Diagnostics {
    private static BufferedWriter ticks, queries, trace;
    private static boolean failed;
    private static void disable(Exception cause) {
        failed = true;
        System.err.println("[FPU] disabling CSV diagnostics after a write failure: " + cause);
        for (var writer : new BufferedWriter[]{ticks, queries, trace}) {
            if (writer != null) try {
                writer.close();
            } catch (IOException e) {
                cause.addSuppressed(e);
            }
        }
    }
    private static BufferedWriter open(String name, String header) throws IOException {
        var dir = Files.createDirectories(Path.of("logs"));
        var out = Files.newBufferedWriter(dir.resolve("fpu-" + name + ".csv"), CREATE, TRUNCATE_EXISTING);
        out.write(header + "\n");
        return out;
    }
    public static synchronized void tick(int tick, long nanos) {
        if (failed) return;
        try {
            if (ticks == null) ticks = open("ticks","tick,msptNanos,usedBytes");
            var jvm = Runtime.getRuntime();
            ticks.write(tick + "," + nanos + "," + (jvm.totalMemory()-jvm.freeMemory()) + "\n");
            ticks.flush();
            if (queries != null) queries.flush();
            if (trace != null) trace.flush();
        } catch (IOException | SecurityException e) { disable(e); }
    }
    static synchronized void query(String row, String ids) {
        if (failed) return;
        try {
            if (queries == null) queries = open("queries",
                "tick,size,candidates,checks,recomputes,maintenanceNanos,lookupNanos,sortNanos,checkNanos,recomputeNanos,reason,world,x,y,z,query,rosterReused,pathsReused,indexReused,planReused,columnPlan" + (Config.SPECIES ? ",species" : ""));
            queries.write(row + "\n");
            if (ids != null) {
                if (trace == null) trace = open("trace","world,query,tick,checksInOrder");
                trace.write(ids + "\n");
            }
            if (!Config.STATS) {
                queries.flush();
                if (trace != null) trace.flush();
            }
        } catch (IOException | SecurityException e) { disable(e); }
    }
    private Diagnostics() {}
}
