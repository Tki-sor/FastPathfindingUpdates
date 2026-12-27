package dev.fpu;

import dev.fpu.index.NavigationIndex;
import dev.fpu.index.OrderedProjection;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Rerun the broad phase against the stored real hits. No game code or live world needed. */
public final class SnapshotReplay {
    public record Outcome(int rows, int hits, int differences) {}

    public static Outcome replay(List<String> lines) {
        if (lines.size() < 2 || !lines.get(0).startsWith("tick,query,grid,cap,x,y,z,"))
            throw new IllegalArgumentException("Expected a nonempty fpu-mismatch CSV");
        String[] header = lines.get(1).split(",");
        boolean compact = header.length >= 20 && Boolean.parseBoolean(header[19]);
        boolean presentOnly = header.length >= 21 && Boolean.parseBoolean(header[20]);
        boolean column = header.length >= 22 && Boolean.parseBoolean(header[21]);
        if (column && (!compact || presentOnly)) throw new IllegalArgumentException("Invalid column snapshot");
        var present = new ArrayList<Object>();
        var projection = new OrderedProjection<Object>(lines.size(),num(header,2),num(header,3));
        var index = new NavigationIndex<Object>(num(header,2),num(header,3),0);
        var ordered = new ArrayList<Object>();
        var refs = new HashMap<Integer,Object>();
        var expected = new BitSet();
        int differences = 0;
        index.beginSync();
        for (int i=1;i<lines.size();i++) {
            String[] f = lines.get(i).split(",");
            if (f.length < 19 || f.length > 22 || f.length != header.length ||
                    !Arrays.equals(f,19,f.length,header,19,header.length) ||
                    num(f,7) != i-1 || !Arrays.equals(f,0,7,header,0,7))
                throw new IllegalArgumentException("Mixed query or out-of-order row "+i);
            Object mob = new Object();
            ordered.add(mob);
            Object nav = refs.computeIfAbsent(num(f,8),k->new Object());
            Object path = refs.computeIfAbsent(num(f,9),k->new Object());
            if (presentOnly) {
                // A finished path can have zero remaining nodes. Only -1 denotes null.
                if (num(f,9) != -1) present.add(mob);
            } else if (compact) projection.add(mob,Double.parseDouble(f[10]),Double.parseDouble(f[12]),
                    num(f,13),num(f,15),num(f,16));
            else index.track(mob,nav,path,Double.parseDouble(f[10]),Double.parseDouble(f[12]),
                    num(f,13),num(f,15),num(f,16));
            if (Boolean.parseBoolean(f[17])) expected.set(i-1);
        }
        index.endSync();
        int x = num(header,4), z = num(header,6);
        var projected = presentOnly ? present : column ? projection.column(x,z)
                : compact ? projection.plan(x,z,ordered.size(),true) : null;
        try (var plan = projected == null ? index.plan(x,z,false) : null) {
            for (int i=0;i<ordered.size();i++) {
                int computed = projected != null ? projected.indexOf(ordered.get(i)) : plan.indexOf(ordered.get(i));
                int recorded = num(lines.get(i+1).split(","),18);
                if (computed != recorded || (expected.get(i) && computed < 0)) {
                    System.out.printf("member=%d hit=%s recorded=%d replayed=%d%n",i,expected.get(i),recorded,computed);
                    differences++;
                }
            }
        }
        return new Outcome(ordered.size(),expected.cardinality(),differences);
    }

    private static int num(String[] fields,int i) { return Integer.parseInt(fields[i]); }
    public static void main(String[] args) throws IOException {
        if (args.length!=1) throw new IllegalArgumentException("Use -Psnapshot=logs/fpu-mismatch-....csv");
        var result = replay(Files.readAllLines(Path.of(args[0])));
        System.out.println(result);
        if (result.differences > 0) throw new AssertionError("Plan differs from the snapshot or misses a recorded hit");
    }
    private SnapshotReplay() {}
}
