// JDK 25: java tools/bench/Profile.java run.jfr [--stack dev.fpu.] [--limit 5]
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.*;
import jdk.jfr.consumer.*;

/** Separate event families because the samplers have different periods and denominators. */
public final class Profile {
    private static final String TICK = "net.minecraft.server.MinecraftServer.tick";
    private static final String UPDATE = "net.minecraft.server.level.ServerLevel.sendBlockUpdated";
    private static final String ALLOC = "jdk.ObjectAllocationSample";
    private static final String[] TYPES = {
        "jdk.ExecutionSample", "jdk.NativeMethodSample", "jdk.CPUTimeSample", ALLOC
    };

    private static final Properties aliases = new Properties();
    private static String tickMethod = TICK + "Server", update = UPDATE, region;
    private static String typeName(String full) {
        return aliases.getProperty(full,full);
    }
    private static String method(RecordedFrame frame) {
        var method = frame.getMethod();
        var owner = method.getType().getName();
        String id = method.getName();
        return typeName(owner) + "." + aliases.getProperty(owner+"."+id+method.getDescriptor(),aliases.getProperty(id,id));
    }

    private static String percent(long n, long total) {
        return total == 0 ? "n/a" : String.format(Locale.ROOT, "%.3f%%", 100.0 * n / total);
    }

    private static void top(String title, Map<String, Long> map, long total, int limit) {
        if (map.isEmpty()) return;
        System.out.println("\n" + title);
        map.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed()
            .thenComparing(Map.Entry.comparingByKey())).limit(limit).forEach(e ->
                System.out.printf("%14d %9s  %s%n", e.getValue(), percent(e.getValue(), total), e.getKey()));
    }

    private static final class Samples {
        final Map<String, Long> self = new HashMap<>(), inclusive = new HashMap<>(), allocated = new HashMap<>();
        final Map<String, Map<String, Long>> stacks = new LinkedHashMap<>();
        long server, tick, truncatedOut, total, fpu, updates, both;

        Samples(List<String> filters) {
            for (String filter : filters) stacks.put(filter, new HashMap<>());
        }

        void accept(RecordedEvent e, boolean allocation) {
            var thread = e.hasField("sampledThread") ? e.getThread("sampledThread") : e.getThread();
            if (thread == null || !"Server thread".equals(thread.getJavaName())) return;
            server++;
            var trace = e.getStackTrace();
            if (trace == null) return;
            var frames = trace.getFrames().stream().filter(f -> f.getMethod() != null).toList();
            var names = new LinkedHashSet<String>();
            for (var frame : frames) names.add(method(frame));
            if (!names.contains(tickMethod) && !names.contains(TICK + "Children")) {
                if (trace.isTruncated()) truncatedOut++;
                return;
            }
            if (region != null && names.stream().noneMatch(name -> name.contains(region))) return;
            tick++;
            long weight = allocation ? e.getLong("weight") : 1;
            total += weight;
            boolean mod = names.stream().anyMatch(n -> n.startsWith("dev.fpu."));
            boolean block = names.contains(update);
            if (mod) fpu += weight;
            if (block) updates += weight;
            if (mod && block) both += weight;
            // JVM frames are leaf first. Count a recursive method once per sample.
            self.merge(names.getFirst(), weight, Long::sum);
            for (var name : names) inclusive.merge(name, weight, Long::sum);
            if (allocation) {
                var type = e.getClass("objectClass");
                allocated.merge(type == null ? "<unknown>" : typeName(type.getName()), weight, Long::sum);
            }
            for (var filter : stacks.entrySet()) {
                if (names.stream().noneMatch(n -> n.contains(filter.getKey()))) continue;
                var stack = new StringBuilder();
                for (var frame : frames) {
                    stack.append("\n    ").append(method(frame));
                    if (frame.getLineNumber() > 0) stack.append(':').append(frame.getLineNumber());
                }
                if (trace.isTruncated()) stack.append("\n    ... truncated");
                filter.getValue().merge(stack.toString(), weight, Long::sum);
            }
        }

        void print(String type, int limit) {
            String unit = type.equals(ALLOC) ? "sampled weight (estimated bytes)" : "samples";
            System.out.printf("%n%s  server=%d  tick=%d  excludedTruncated=%d  total=%d %s%n",
                type, server, tick, truncatedOut, total, unit);
            if (tick == 0) return;
            System.out.printf("dev.fpu.* %d (%s)   ServerLevel.sendBlockUpdated %d (%s)   both %d (%s)%n",
                fpu, percent(fpu,total), updates, percent(updates,total), both, percent(both,total));
            top("Allocated classes", allocated, total, 50);
            top("Self", self, total, 50);
            top("Inclusive", inclusive, total, 50);
            stacks.forEach((filter, values) -> {
                System.out.println("\nStack filter " + filter + "  distinct=" + values.size());
                top("Leaf to root", values, total, limit);
            });
        }
    }

    public static void main(String[] args) throws IOException {
        if (args.length == 0) throw new IllegalArgumentException("Profile.java file.jfr [--stack text]... [--limit n]");
        int limit = 5;
        var filters = new ArrayList<String>();
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--limit") && i + 1 < args.length) limit = Integer.parseInt(args[++i]);
            else if (args[i].equals("--aliases") && i + 1 < args.length) {
                try(var reader = Files.newBufferedReader(Path.of(args[++i]))) { aliases.load(reader); }
            }
            else if (args[i].equals("--region") && i + 1 < args.length) region = args[++i];
            else if (args[i].equals("--stack") && i + 1 < args.length) filters.add(args[++i]);
            else throw new IllegalArgumentException("Unexpected or incomplete option " + args[i]);
        }
        if (limit < 1) throw new IllegalArgumentException("--limit must be positive");
        tickMethod = aliases.getProperty("@tick", TICK+"Server");
        update = aliases.getProperty("@update", UPDATE);
        var samples = new LinkedHashMap<String, Samples>();
        for (String type : TYPES) samples.put(type, new Samples(filters));
        try (var recording = new RecordingFile(Path.of(args[0]))) {
            while (recording.hasMoreEvents()) {
                var event = recording.readEvent();
                var type = event.getEventType().getName();
                var group = samples.get(type);
                if (group != null) group.accept(event, type.equals(ALLOC));
            }
        }
        System.out.println("Server thread under MinecraftServer.tickServer or tickChildren. Overloads grouped by name.");
        if (region != null) System.out.println("Stack must contain " + region + ".");
        for (var entry : samples.entrySet()) entry.getValue().print(entry.getKey(), limit);
        if (samples.values().stream().noneMatch(s -> s.tick > 0)) {
            throw new IllegalStateException("No matching tick stacks. Check the mappings, sampler settings and stack depth.");
        }
    }
}
