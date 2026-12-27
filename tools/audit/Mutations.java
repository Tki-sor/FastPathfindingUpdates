import java.io.IOException;
import java.lang.classfile.*;
import java.lang.classfile.constantpool.FieldRefEntry;
import java.lang.classfile.instruction.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.jar.JarFile;

/**
 * JDK 25: java -Xmx384m tools/audit/Mutations.java [versions...]
 * Inspect local server archives before runtime transformers. Patched files take
 * precedence over Minecraft base classes. No game classes are loaded.
 */
public final class Mutations {
    private static final Path CACHE = Path.of(".cache/mc");
    private static final Path OUTPUT = Path.of("evidence/mutations");
    private static final String ENTITY = "net/minecraft/world/entity/Entity", MOB = "net/minecraft/world/entity/Mob";
    private static final String NAV = "net/minecraft/world/entity/ai/navigation/PathNavigation";
    private static final String ROUTE = "net/minecraft/world/level/pathfinder/Path";
    private static final String LEVEL = "net/minecraft/server/level/ServerLevel";
    private static final String NODE = "net/minecraft/world/level/pathfinder/Node";
    private static final Map<String, List<String>> TRACKED = Map.of(
            ENTITY, List.of("position", "vehicle"), MOB, List.of("navigation"),
            NAV, List.of("path", "hasDelayedRecomputation"), ROUTE, List.of("nodes", "nextNodeIndex"),
            LEVEL, List.of("navigatingMobs"), NODE, List.of("x", "y", "z"));
    private final ClassFile classFile = ClassFile.of();
    private final Map<String, String> aliases = new HashMap<>(), names = new HashMap<>(), parents = new HashMap<>();
    private final Map<String, Set<String>> declarations = new HashMap<>();
    private final List<Site> sites = new ArrayList<>();
    private final SortedSet<String> fieldInfo = new TreeSet<>();
    private final StringBuilder report = new StringBuilder();
    private record Site(String from, String owner, String field, String type, boolean write, String uses) {}

    public static void main(String[] args) throws IOException {
        Files.createDirectories(OUTPUT);
        List<String> versions = args.length == 0 ? List.of("1.20.1", "1.21.1", "26.1.2", "26.4.1", "26.4")
                : List.of(args);
        for (String v : versions) {
            if (!v.matches("\\d+(?:\\.\\d+){1,2}")) throw new IllegalArgumentException(v);
            boolean old = v.startsWith("1.");
            new Mutations().run(v, "vanilla", old ? "obf" : "official",
                    CACHE.resolve("META-INF/versions/" + v + "/server-" + v + ".jar"));
            Path fabric = Path.of(".servers/fabric-" + v);
            new Mutations().run(v, "fabric", old ? "intermediary" : "official",
                    old ? single(fabric.resolve(".fabric/remappedJars"), "server-intermediary.jar")
                            : fabric.resolve("versions/" + v + "/server-" + v + ".jar"));
            String loader = v.equals("1.20.1") ? "forge" : "neoforge";
            Path root = Path.of(".servers/" + loader + "-" + v + "/libraries/net");
            Path library = root.resolve(loader.equals("forge") ? "minecraftforge/forge" : "neoforged/neoforge");
            Path universal = single(library, "-universal.jar");
            if (old) {
                new Mutations().run(v, loader, loader.equals("forge") ? "srg" : "official",
                        single(library, "-server.jar"), single(root.resolve("minecraft/server"), "-srg.jar"), universal);
            } else {
                new Mutations().run(v, loader, "official",
                        single(root.resolve("neoforged/minecraft-server-patched"), ".jar"), universal);
            }
        }
    }

    private static Path single(Path parent, String suffix) throws IOException {
        try (var files = Files.walk(parent)) {
            var matches = files.filter(p -> p.getFileName().toString().endsWith(suffix)).toList();
            if (matches.size() != 1) throw new IOException("Expected one " + suffix + " under " + parent);
            return matches.getFirst();
        }
    }

    private void mappings(String v, String namespace) throws IOException {
        if (namespace.equals("official")) {
            TRACKED.forEach((owner, fields) -> fields.forEach(f -> names.put(owner + "." + f, f)));
            return;
        }
        Map<String, String> classes = new HashMap<>(), fields = new HashMap<>();
        String owner = "";
        for (String line : Files.readAllLines(CACHE.resolve(v + ".txt"))) {
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (!line.startsWith(" ")) {
                String[] pair = line.substring(0, line.length() - 1).replace('.', '/').split(" -> ");
                owner = pair[0];
                classes.put(pair[1], owner);
            } else if (TRACKED.containsKey(owner) && !line.contains("(")) {
                String[] pair = line.strip().split(" ");
                if (pair.length == 4 && TRACKED.get(owner).contains(pair[1])) fields.put(owner + "." + pair[3], pair[1]);
            }
        }
        if (namespace.equals("obf")) {
            aliases.putAll(classes);
            names.putAll(fields);
            return;
        }
        boolean srg = namespace.equals("srg");
        Path source = CACHE.resolve(srg ? "config/joined.tsrg" : v + "/mappings/mappings.tiny");
        for (String line : Files.readAllLines(source)) {
            if (line.isBlank() || line.startsWith("\t\t")) continue;
            String[] tokens = line.strip().split("\\s+");
            if (!line.startsWith("\t")) {
                owner = classes.get(tokens[srg ? 0 : 1]);
                if (!srg && owner != null) aliases.put(tokens[2], owner);
            } else if (owner != null && TRACKED.containsKey(owner) && (srg ? !tokens[1].startsWith("(") : tokens[0].equals("f"))) {
                String key = owner + "." + tokens[srg ? 0 : 2];
                if (fields.containsKey(key)) names.put(owner + "." + tokens[srg ? 1 : 3], fields.get(key));
            }
        }
    }

    private String named(String name) {
        return aliases.getOrDefault(name, name);
    }

    private void read(Path jar, Set<String> targets) throws IOException {
        report.append(jar.getFileName()).append(" sha256=").append(hash(Files.readAllBytes(jar))).append('\n');
        try (var file = new JarFile(jar.toFile())) {
            for (var entry : Collections.list(file.entries())) {
                if (!entry.getName().endsWith(".class")) continue;
                ClassModel model;
                try (var stream = file.getInputStream(entry)) {
                    model = classFile.parse(stream.readAllBytes());
                }
                String cls = named(model.thisClass().asInternalName());
                if (parents.containsKey(cls)) continue;
                parents.put(cls, model.superclass().map(c -> named(c.asInternalName())).orElse(null));
                for (var f : model.fields()) {
                    String field = f.fieldName().stringValue();
                    if (!targets.contains(field)) continue;
                    declarations.computeIfAbsent(cls, k -> new HashSet<>()).add(field + ":" + f.fieldType().stringValue());
                    String label = names.get(cls + "." + field);
                    if (label != null) fieldInfo.add(cls + "." + label + "=" + field + ":" + f.fieldType().stringValue());
                }
                for (var constant : model.constantPool()) {
                    if (constant instanceof FieldRefEntry f && targets.contains(f.name().stringValue())) {
                        for (MethodModel m : model.methods()) m.code().ifPresent(code -> scan(cls, m, code, targets));
                        break;
                    }
                }
            }
        }
    }

    private void scan(String cls, MethodModel method, CodeModel code, Set<String> targets) {
        String caller = cls + "." + method.methodName().stringValue() + method.methodType().stringValue();
        List<Site> reads = new ArrayList<>();
        StringJoiner collectionCalls = new StringJoiner(",");
        int ordinal = 0;
        for (CodeElement e : code) {
            if (!(e instanceof Instruction instruction)) continue;
            if (instruction instanceof FieldInstruction f && targets.contains(f.name().stringValue())) {
                boolean write = f.opcode() == Opcode.PUTFIELD;
                String name = f.name().stringValue(), type = f.type().stringValue();
                if (write || (f.opcode() == Opcode.GETFIELD
                        && (type.equals("Ljava/util/List;") || type.equals("Ljava/util/Set;")))) {
                    String owner = named(f.owner().asInternalName());
                    Site site = new Site(caller + " #" + ordinal, owner, name, type, write, "");
                    if (write) sites.add(site);
                    else reads.add(site);
                }
            } else if (instruction instanceof InvokeInstruction call) {
                String owner = call.owner().asInternalName();
                if (owner.equals("java/util/List") || owner.equals("java/util/Set")
                        || owner.equals("java/util/Iterator") || named(owner).equals(ROUTE)) {
                    collectionCalls.add(named(owner) + "." + call.name().stringValue());
                }
            }
            ordinal++;
        }
        for (Site s : reads) sites.add(new Site(s.from, s.owner, s.field, s.type, false, collectionCalls.toString()));
    }

    private String declaring(Site site) {
        for (String c = site.owner; c != null; c = parents.get(c)) {
            if (declarations.getOrDefault(c, Set.of()).contains(site.field + ":" + site.type)) return c;
        }
        return null;
    }

    private void run(String version, String loader, String namespace, Path... sources) throws IOException {
        mappings(version, namespace);
        Set<String> targets = new HashSet<>();
        for (String key : names.keySet()) targets.add(key.substring(key.lastIndexOf('.') + 1));
        report.append(version).append(' ').append(loader).append(' ').append(namespace).append('\n');
        for (Path source : sources) read(source, targets);
        int expected = TRACKED.values().stream().mapToInt(List::size).sum();
        if (fieldInfo.size() != expected) throw new IllegalStateException("Expected " + expected + " fields: " + fieldInfo);
        report.append("classes=").append(parents.size()).append('\n');
        fieldInfo.forEach(s -> report.append("FIELD ").append(s).append('\n'));
        List<String> lines = new ArrayList<>();
        SortedMap<String, Integer> writes = new TreeMap<>();
        for (Site site : sites) {
            String owner = declaring(site);
            String label = names.get(owner + "." + site.field);
            if (label == null) continue;
            String key = owner.substring(owner.lastIndexOf('/') + 1) + "." + label;
            if (site.write) writes.merge(key, 1, Integer::sum);
            lines.add((site.write ? "WRITE " : "READ ") + key + " " + site.from
                    + (site.owner.equals(owner) ? "" : " fieldOwner=" + site.owner)
                    + (site.uses.isEmpty() ? "" : " collectionCallsInMethod=" + site.uses));
        }
        report.append("PUTFIELD=").append(writes).append('\n');
        report.append("Callers use official class names with runtime method names and descriptors. # is zero-based instruction index.\n")
                .append("READ lists all reads of nodes and navigatingMobs. Collection calls are method-wide hints only.\n");
        Collections.sort(lines);
        lines.forEach(line -> report.append(line).append('\n'));
        Files.writeString(OUTPUT.resolve(version + "-" + loader + ".txt"), report);
        System.out.println(version + " " + loader + " " + writes);
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new AssertionError(unavailable);
        }
    }
}
