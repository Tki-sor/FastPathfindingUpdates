import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.*;
import java.lang.classfile.instruction.*;
import java.lang.reflect.AccessFlag;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

/** JDK 25 source launcher. Inspects the vanilla server without loading any game classes. */
public final class Vanilla {
    private static final Path CACHE = Path.of(".cache/mc");
    private static final String ENTITY = "net/minecraft/world/entity/";
    private static final String MOB = ENTITY + "Mob", BASE = ENTITY + "Entity";
    private static final String NAV = ENTITY + "ai/navigation/PathNavigation";
    private static final String PATH = "net/minecraft/world/level/pathfinder/Path";
    private static final String NODE = "net/minecraft/world/level/pathfinder/Node";
    private static final String CORE = "net/minecraft/core/";
    private static final String VEC = CORE + "Vec3i", BLOCK = CORE + "BlockPos";
    private static final String POINT = "net/minecraft/world/phys/Vec3";
    private static final String POS = CORE + "Position";
    private static final String SERVER = "net/minecraft/server/level/ServerLevel";
    private static final String MTH = "net/minecraft/util/Mth";
    private static final String CALLBACKS = SERVER + "$EntityCallbacks", FINDER = PATH + "Finder";
    private static final Set<String> TYPES = Set.of(BASE, MOB, NAV, PATH, NODE, VEC, BLOCK, POINT, POS,
            SERVER, MTH, CALLBACKS, FINDER);
    private static final Pattern MEMBER = Pattern.compile(
            "(?:\\d+:\\d+:)?(\\S+) ([^ (]+)(\\([^)]*\\))?(?::\\d+:\\d+)? -> (\\S+)");
    private static final Pattern OBJECT = Pattern.compile("L([^;]+);");
    private static final String APPROVED = "2390c7e58e12d024be1f73b13e3eebed8b09fa8d69d56574c50d79ac940f81af";
    private final String version;
    private final Path jar;
    private final boolean old;
    private final String minecart;
    private final Map<String, String> raw = new HashMap<>(), official = new HashMap<>(), tiny = new HashMap<>();
    private final Map<String, String> members = new HashMap<>(), labels = new HashMap<>();
    private final Map<String, String> parents = new HashMap<>();
    private final Map<String, ClassModel> selected = new HashMap<>();
    private final StringBuilder report = new StringBuilder(), bodies = new StringBuilder();
    private final ClassFile reader = ClassFile.of();
    private final List<String> allowed = new ArrayList<>(), fabric = new ArrayList<>();
    private final List<String> navigations = new ArrayList<>(), fabricNavigations = new ArrayList<>();

    public static void main(String[] args) throws IOException {
        boolean preview = args.length > 0 && args[0].equals("--describe");
        List<String> versions = Arrays.asList(args).subList(preview ? 1 : 0, args.length);
        if (versions.isEmpty()) versions = List.of("1.20.1", "1.21.1", "26.1.2", "26.4.1", "26.4");
        for (String version : versions) new Vanilla(version).audit(preview);
    }

    private Vanilla(String version) throws IOException {
        if (!version.matches("\\d+(?:\\.\\d+){1,2}")) throw new IllegalArgumentException(version);
        this.version = version;
        this.jar = CACHE.resolve("META-INF/versions/" + version + "/server-" + version + ".jar");
        old = version.startsWith("1.");
        minecart = ENTITY + (old ? "vehicle/Minecart" : "vehicle/minecart/Minecart");
        if (old) mappings();
    }

    private static String descriptor(String name) {
        return switch (name) {
            case "boolean" -> "Z";
            case "byte" -> "B";
            case "short" -> "S";
            case "char" -> "C";
            case "int" -> "I";
            case "long" -> "J";
            case "double" -> "D";
            case "float" -> "F";
            case "void" -> "V";
            default -> name.endsWith("[]") ? "[" + descriptor(name.substring(0, name.length() - 2))
                    : "L" + name.replace('.', '/') + ";";
        };
    }

    private void mappings() throws IOException {
        List<String> lines = Files.readAllLines(CACHE.resolve(version + ".txt"));
        for (String line : lines) {
            if (line.startsWith(" ") || !line.endsWith(":") || line.startsWith("#")) continue;
            String[] pair = line.substring(0, line.length() - 1).replace('.', '/').split(" -> ");
            raw.put(pair[0], pair[1]);
            official.put(pair[1], pair[0]);
        }
        String owner = "";
        for (String line : lines) {
            if (line.startsWith("#")) continue;
            if (!line.startsWith(" ")) {
                owner = line.split(" -> ")[0].replace('.', '/');
                continue;
            }
            if (!TYPES.contains(owner)) continue;
            var match = MEMBER.matcher(line.strip());
            if (!match.matches()) continue;
            String name = match.group(2);
            StringBuilder type = new StringBuilder();
            if (match.group(3) != null) {
                type.append('(');
                for (String t : match.group(3).substring(1, match.group(3).length() - 1).split(",")) {
                    if (!t.isEmpty()) type.append(descriptor(t));
                }
                type.append(')');
            }
            type.append(descriptor(match.group(1)));
            members.put(owner + "." + name + type, match.group(4));
            labels.put(owner + "." + match.group(4) + type, name);
        }
        try (var linesTiny = Files.lines(CACHE.resolve(version + "/mappings/mappings.tiny"))) {
            linesTiny.filter(l -> l.startsWith("c\t")).forEach(l -> {
                String[] pair = l.split("\t");
                tiny.put(pair[1], pair[2]);
            });
        }
    }

    private String named(String type) {
        return official.getOrDefault(type, type);
    }

    private String normalize(String desc) {
        if (!old) return desc;
        return OBJECT.matcher(desc).replaceAll(m -> java.util.regex.Matcher.quoteReplacement("L" + named(m.group(1)) + ";"));
    }

    private String label(String owner, String name, String desc) {
        if (!old) return name;
        for (String c = owner; c != null; c = parents.get(c)) {
            String result = labels.get(c + "." + name + desc);
            if (result != null) return result;
        }
        return name;
    }

    private ClassModel load(JarFile game, String name) throws IOException {
        try (InputStream in = game.getInputStream(game.getJarEntry(raw.getOrDefault(name, name) + ".class"))) {
            return reader.parse(in.readAllBytes());
        }
    }

    private boolean derives(String type, String parent) {
        for (String c = type; c != null; c = parents.get(c)) if (parent.equals(c)) return true;
        return false;
    }

    private static void require(boolean value, String reason) {
        if (!value) throw new IllegalStateException(reason);
    }

    private void inspectClasses(JarFile game) throws IOException {
        for (var file : Collections.list(game.entries())) {
            if (!file.getName().endsWith(".class")) continue;
            try (InputStream in = game.getInputStream(file)) {
                ClassModel model = reader.parse(in.readAllBytes());
                String name = named(model.thisClass().asInternalName());
                parents.put(name, model.superclass().map(c -> named(c.asInternalName())).orElse(null));
                if (TYPES.contains(name)) selected.put(name, model);
            }
        }
        require(selected.keySet().equals(TYPES), "Incomplete primary class set " + selected.keySet());
        for (String name : parents.keySet()) {
            if (derives(name, MOB) || derives(name, NAV) || derives(name, BLOCK)) {
                selected.put(name, load(game, name));
            }
        }
        report.append("classCount=").append(parents.size()).append('\n');
    }

    private record Method(String owner, String name, String desc) {
        @Override public String toString() { return owner + "." + name + desc; }
    }

    private MethodModel declared(String owner, Method key) {
        String name = old ? Objects.requireNonNull(members.get(key.toString()), key.toString()) : key.name;
        return selected.get(owner).methods().stream()
                .filter(m -> m.methodName().equalsString(name) && normalize(m.methodType().stringValue()).equals(key.desc))
                .findFirst().orElse(null);
    }

    private String overrides(String concrete, List<Method> methods, JarFile game) throws IOException {
        for (Method method : methods) {
            for (String c = concrete; !c.equals(method.owner); c = parents.get(c)) {
                if (!selected.containsKey(c)) selected.put(c, load(game, c));
                if (declared(c, method) != null) return c + "." + method.name;
            }
        }
        return null;
    }

    private String ref(String owner, String name, String type) {
        String c = named(owner), d = normalize(type);
        return c + "." + label(c, name, d) + d;
    }

    private String shape(Method method) {
        MethodModel model = Objects.requireNonNull(declared(method.owner, method), method.toString());
        var code = model.code().orElseThrow();
        require(code.exceptionHandlers().isEmpty(), "Unexpected handler in " + method);
        Map<Label, Integer> targets = new HashMap<>();
        List<Instruction> instructions = new ArrayList<>();
        for (CodeElement e : code) {
            if (e instanceof LabelTarget t) targets.put(t.label(), instructions.size());
            if (e instanceof Instruction i) instructions.add(i);
        }
        StringJoiner result = new StringJoiner(" ");
        for (Instruction i : instructions) {
            String operand = switch (i) {
                case InvokeInstruction m -> ref(m.owner().asInternalName(), m.name().stringValue(), m.type().stringValue());
                case FieldInstruction f -> ref(f.owner().asInternalName(), f.name().stringValue(), f.type().stringValue());
                case TypeCheckInstruction t -> named(t.type().asInternalName());
                case NewObjectInstruction n -> named(n.className().asInternalName());
                case BranchInstruction b -> Objects.requireNonNull(targets.get(b.target())).toString();
                case ConstantInstruction c -> String.valueOf(c.constantValue());
                case LoadInstruction load -> Integer.toString(load.slot());
                case StoreInstruction store -> Integer.toString(store.slot());
                default -> {
                    require(i.sizeInBytes() == 1, "Unsupported instruction " + i);
                    yield "";
                }
            };
            result.add(i.opcode().name() + (operand.isEmpty() ? "" : ":" + operand));
        }
        return result.toString();
    }

    private void checkMethod(Method method) {
        String instructions = shape(method);
        bodies.append(method).append('=').append(instructions).append('\n');
        report.append(method).append(" sha256=").append(hash(instructions.getBytes(StandardCharsets.UTF_8))).append('\n');
    }

    private void field(String owner, String name, String desc, boolean immutable) {
        var fields = selected.get(owner).fields().stream().filter(f -> {
            String d = normalize(f.fieldType().stringValue());
            return d.equals(desc) && label(owner, f.fieldName().stringValue(), d).equals(name);
        }).toList();
        require(fields.size() == 1, "Missing or duplicate field " + owner + "." + name);
        require(!immutable || fields.getFirst().flags().has(AccessFlag.FINAL), "Mutable field " + owner + "." + name);
        report.append(owner).append('.').append(name).append(' ').append(desc).append(" final=")
                .append(fields.getFirst().flags().has(AccessFlag.FINAL)).append('\n');
    }

    private boolean navigationSet(Instruction i) {
        return i instanceof FieldInstruction f && named(f.owner().asInternalName()).equals(SERVER)
                && label(SERVER, f.name().stringValue(), f.type().stringValue()).equals("navigatingMobs")
                && f.type().equalsString("Ljava/util/Set;");
    }

    private static List<Instruction> instructions(MethodModel m) {
        return m.code().orElseThrow().elementStream().filter(Instruction.class::isInstance)
                .map(Instruction.class::cast).toList();
    }

    private void sources() {
        String set = "it/unimi/dsi/fastutil/objects/ObjectOpenHashSet";
        int assignments = 0;
        for (MethodModel m : selected.get(SERVER).methods()) {
            if (!m.methodName().equalsString("<init>")) continue;
            List<Instruction> code = instructions(m);
            for (int i = 0; i < code.size(); i++) {
                if (code.get(i).opcode() == Opcode.PUTFIELD && navigationSet(code.get(i))) {
                    require(code.get(i - 1) instanceof InvokeInstruction init
                                    && set.equals(init.owner().asInternalName()) && init.name().equalsString("<init>"),
                            "Unexpected navigatingMobs constructor");
                    assignments++;
                }
            }
        }
        require(assignments == 1, "Expected one assignment to navigatingMobs");
        report.append("navigatingMobs=").append(set).append('\n');
        for (String action : List.of("add", "remove")) {
            String name = action.equals("add") ? "onTrackingStart" : "onTrackingEnd";
            Method key = new Method(CALLBACKS, name, "(L" + BASE + ";)V");
            List<Instruction> code = instructions(Objects.requireNonNull(declared(CALLBACKS, key), key.toString()));
            int matches = 0;
            for (int i = 0; i < code.size(); i++) {
                if (navigationSet(code.get(i))) {
                    require(code.get(i + 2) instanceof InvokeInstruction call && call.name().equalsString(action)
                                    && call.owner().asInternalName().equals("java/util/Set"),
                            "Unexpected tracking operation in " + name);
                    matches++;
                }
            }
            require(matches == 1, "Expected one navigation change in " + name);
            report.append(name).append("=navigatingMobs.").append(action).append('\n');
        }
        Method key = new Method(FINDER, "reconstructPath", "(L" + NODE + ";L" + BLOCK + ";Z)L" + PATH + ";");
        Instruction first = instructions(Objects.requireNonNull(declared(FINDER, key), key.toString())).getFirst();
        if (first instanceof NewObjectInstruction n && n.className().asInternalName().equals("java/util/ArrayList")) {
            report.append("reconstructPath=new java.util.ArrayList\n");
        } else {
            require(first instanceof InvokeInstruction i && i.owner().asInternalName().equals("com/google/common/collect/Lists")
                            && i.name().equalsString("newArrayList") && i.type().equalsString("()Ljava/util/ArrayList;"),
                    "Unknown path node list factory");
            report.append("reconstructPath=Guava Lists.newArrayList()\n");
        }
    }

    private void loop() {
        String state = "Lnet/minecraft/world/level/block/state/BlockState;";
        Method key = new Method(SERVER, "sendBlockUpdated", "(L" + BLOCK + ";" + state + state + "I)V");
        var code = instructions(Objects.requireNonNull(declared(SERVER, key), key.toString()));
        List<String> calls = new ArrayList<>();
        int loops = 0;
        for (int i = 0; i < code.size(); i++) {
            Instruction e = code.get(i);
            if (navigationSet(e)) {
                require(code.get(i + 1) instanceof InvokeInstruction iter && iter.name().equalsString("iterator")
                                && iter.owner().asInternalName().equals("java/util/Set"),
                        "Unexpected iteration source");
                loops++;
            }
            if (e instanceof InvokeInstruction m) {
                String owner = named(m.owner().asInternalName());
                if (owner.equals(MOB) || owner.equals(NAV)) {
                    calls.add(ref(m.owner().asInternalName(), m.name().stringValue(), m.type().stringValue()));
                }
            }
        }
        require(loops == 1, "Expected one navigatingMobs.iterator() call");
        report.append("navigatingMobs.iterator=1\n");
        report.append(key).append(" orderedInvokes=").append(calls).append('\n');
        require(calls.equals(List.of(MOB + ".getNavigation()L" + NAV + ";", NAV + ".shouldRecomputePath(L"
                + BLOCK + ";)Z", NAV + ".recomputePath()V")), "Unexpected calls " + calls);
    }

    // PathNavigation's own field writes are covered by MutationHooks. Reject
    // extra writers in a concrete subclass or any intermediate superclass.
    private String navigationWrite(String concrete) {
        for (String owner = concrete; !owner.equals(NAV); owner = parents.get(owner)) {
            for (var method : selected.get(owner).methods()) {
                if (method.code().isEmpty()) continue;
                for (var e : method.code().orElseThrow()) {
                    if (!(e instanceof FieldInstruction f) || f.opcode() != Opcode.PUTFIELD
                            || !derives(named(f.owner().asInternalName()), NAV)) continue;
                    String desc = normalize(f.type().stringValue());
                    String field = label(NAV, f.name().stringValue(), desc);
                    if (field.equals("path") && desc.equals("L" + PATH + ";")
                            || field.equals("hasDelayedRecomputation") && desc.equals("Z"))
                        return owner + "." + method.methodName().stringValue() + " writes " + field;
                }
            }
        }
        return null;
    }

    private void verifyNavigations(JarFile game, List<Method> methods) throws IOException {
        var inherited = new ArrayList<>(methods);
        var recompute = new Method(NAV, "recomputePath", "()V");
        require(declared(NAV, recompute) != null, "Missing " + recompute);
        inherited.add(recompute);
        for (String concrete : new TreeSet<>(parents.keySet())) {
            if (!derives(concrete, NAV) || selected.get(concrete).flags().has(AccessFlag.ABSTRACT)) continue;
            String reason = overrides(concrete, inherited, game);
            if (reason == null) reason = navigationWrite(concrete);
            if (reason != null) {
                report.append("excluded navigation ").append(concrete).append(" reason=").append(reason).append('\n');
                continue;
            }
            navigations.add(concrete.replace('/', '.'));
            if (old) fabricNavigations.add(Objects.requireNonNull(tiny.get(raw.get(concrete)), concrete).replace('/', '.'));
            report.append("inherited ").append(concrete)
                    .append(" shouldRecomputePath getPath recomputePath subclassPathOrDelayWrites=0\n");
        }
        for (String kind : List.of("Ground", "Flying", "WaterBound", "Amphibious")) {
            String concrete = ENTITY + "ai/navigation/" + kind + "PathNavigation";
            require(navigations.contains(concrete.replace('/', '.')), "Changed navigation " + concrete);
        }
        require(!old || new HashSet<>(fabricNavigations).size() == navigations.size(), "Duplicate intermediary navigation");
        report.append("allowedConcreteNavigations=").append(navigations.size()).append('\n');
    }

    private void verifyPassiveVehicle(JarFile game) throws IOException {
        // Other mounts can cause a passenger to use the mount's navigation.
        var control = new Method(BASE, "getControllingPassenger", "()L" + ENTITY + "LivingEntity;");
        require(derives(minecart, BASE) && !derives(minecart, MOB)
                        && overrides(minecart, List.of(control), game) == null
                        && !selected.get(minecart).flags().has(AccessFlag.ABSTRACT),
                "Unexpected ordinary minecart hierarchy or controlling passenger");
        var controller = Objects.requireNonNull(declared(BASE, control), control.toString());
        var body = instructions(controller);
        require(controller.code().orElseThrow().exceptionHandlers().isEmpty() && body.size() == 2
                        && body.get(0).opcode() == Opcode.ACONST_NULL && body.get(1).opcode() == Opcode.ARETURN,
                "Entity.getControllingPassenger no longer returns constant null");
        var getter = new Method(BASE, "getVehicle", "()L" + BASE + ";");
        var read = instructions(Objects.requireNonNull(declared(BASE, getter), getter.toString()));
        require(read.size() == 3 && read.get(0) instanceof LoadInstruction load && load.slot() == 0
                        && read.get(1) instanceof FieldInstruction f && f.opcode() == Opcode.GETFIELD
                        && ref(f.owner().asInternalName(), f.name().stringValue(), f.type().stringValue())
                                .equals(BASE + ".vehicleL" + BASE + ";")
                        && read.get(2).opcode() == Opcode.ARETURN, "Unexpected Entity.getVehicle read");
        var hierarchy = new StringJoiner(" -> ");
        for (String c = minecart; !BASE.equals(c); c = parents.get(c)) hierarchy.add(c);
        report.append("passiveVehicle=").append(hierarchy.add(BASE))
                .append(" inherited getControllingPassenger=ACONST_NULL,ARETURN getVehicle=Entity.vehicle\n");
    }

    private void verify(JarFile game) throws IOException {
        sources();
        loop();
        List<Method> mobMethods = List.of(new Method(MOB, "getNavigation", "()L" + NAV + ";"),
                new Method(BASE, "isPassenger", "()Z"), new Method(BASE, "getVehicle", "()L" + BASE + ";"),
                new Method(BASE, "getControlledVehicle", "()L" + BASE + ";"), new Method(BASE, "getX", "()D"),
                new Method(BASE, "getY", "()D"), new Method(BASE, "getZ", "()D"));
        List<Method> navMethods = List.of(new Method(NAV, "shouldRecomputePath", "(L" + BLOCK + ";)Z"),
                new Method(NAV, "getPath", "()L" + PATH + ";"));
        List<Method> vecMethods = List.of(new Method(VEC, "closerToCenterThan", "(L" + POS + ";D)Z"),
                new Method(VEC, "distToCenterSqr", "(L" + POS + ";)D"), new Method(VEC, "distToCenterSqr", "(DDD)D"),
                new Method(VEC, "getX", "()I"), new Method(VEC, "getY", "()I"), new Method(VEC, "getZ", "()I"));
        mobMethods.forEach(this::checkMethod);
        navMethods.forEach(this::checkMethod);
        vecMethods.forEach(this::checkMethod);
        for (String axis : List.of("x", "y", "z")) {
            field(NODE, axis, "I", true);
            checkMethod(new Method(POINT, axis, "()D"));
        }
        field(NAV, "path", "L" + PATH + ";", false);
        field(NAV, "mob", "L" + MOB + ";", true);
        field(NAV, "hasDelayedRecomputation", "Z", false);
        field(MOB, "navigation", "L" + NAV + ";", false);
        field(PATH, "nodes", "Ljava/util/List;", false);
        checkMethod(new Method(PATH, "getEndNode", "()L" + NODE + ";"));
        checkMethod(new Method(PATH, "getNodeCount", "()I"));
        checkMethod(new Method(PATH, "getNextNodeIndex", "()I"));
        checkMethod(new Method(PATH, "isDone", "()Z"));
        checkMethod(new Method(POINT, "<init>", "(DDD)V"));
        checkMethod(new Method(MTH, "square", "(D)D"));
        require(overrides(BLOCK, vecMethods, game) == null, "BlockPos overrides checked geometry");
        String mutable = BLOCK + "$MutableBlockPos";
        require(derives(mutable, BLOCK) && overrides(mutable, vecMethods, game) == null, "MutableBlockPos geometry");
        report.append("inherited BlockPos MutableBlockPos geometry\n");
        verifyPassiveVehicle(game);
        verifyNavigations(game, navMethods);
        for (String name : new TreeSet<>(parents.keySet())) {
            if (!derives(name, MOB) || selected.get(name).flags().has(AccessFlag.ABSTRACT)) continue;
            String reason = overrides(name, mobMethods, game);
            if (reason != null) {
                report.append("excluded ").append(name).append(" override=").append(reason).append('\n');
                continue;
            }
            allowed.add(name.replace('/', '.'));
            if (old) fabric.add(Objects.requireNonNull(tiny.get(raw.get(name)), name).replace('/', '.'));
        }
        require(!allowed.isEmpty(), "No allowed mobs");
        report.append("allowedConcreteMobs=").append(allowed.size()).append('\n');
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new AssertionError(unavailable);
        }
    }

    private void writeList(String suffix, List<String> names) throws IOException {
        Path file = Path.of("versions", version + suffix + ".txt");
        if (!Files.exists(file) || !Files.readAllLines(file).equals(names))
            Files.writeString(file, String.join("\n", names) + "\n");
    }

    private void audit(boolean preview) throws IOException {
        report.append("version=").append(version).append(" serverSha256=").append(hash(Files.readAllBytes(jar))).append('\n');
        try (JarFile game = new JarFile(jar.toFile())) {
            inspectClasses(game);
            verify(game);
        }
        String fingerprint = hash(bodies.toString().getBytes(StandardCharsets.UTF_8));
        report.append("normalizedSha256=").append(fingerprint).append('\n');
        if (preview) {
            System.out.print(report);
            System.out.print(bodies);
            return;
        }
        require(APPROVED.equals(fingerprint), "Unreviewed bytecode in " + version + ": " + fingerprint);
        Files.createDirectories(Path.of("evidence/vanilla"));
        Files.createDirectories(Path.of("versions"));
        writeList("-mobs", allowed);
        writeList("-navigations", navigations);
        writeList("-passive-vehicles", List.of(minecart.replace('/', '.')));
        if (old) {
            writeList("-fabric-mobs", fabric);
            writeList("-fabric-navigations", fabricNavigations);
            writeList("-fabric-passive-vehicles", List.of(Objects.requireNonNull(tiny.get(raw.get(minecart)), minecart)
                    .replace('/', '.')));
        }
        Files.writeString(Path.of("evidence/vanilla", version + ".txt"), report);
        System.out.println(version + " allowed=" + allowed.size() + " navigations=" + navigations.size()
                + " normalizedSha256=" + fingerprint);
    }
}
