// JDK 25, project root: java -cp ".cache/deps/*" tools/loaders/GateAudit.java [build/gate-audit.csv] [0.6.0] [build/libs]
import java.io.*;
import java.lang.reflect.InvocationTargetException;
import java.net.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.ZipFile;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/** Check the packaged transform and its vanilla preconditions offline. Never load or emit game classes. */
final class GateAudit {
    private static final String POLICY = "GateBehavior$RunningPolicy";
    private static final String LOOPS = "dev/fpu/hot/GateLoops";
    private static final String REQUIREMENTS = "dev/fpu/hot/MemoryRequirements";
    private static final String STREAM = "java/util/stream/Stream";
    private static final String PREDICATE = "Ljava/util/function/Predicate;";
    private static final String CONSUMER = "Ljava/util/function/Consumer;";
    private final Properties names = new Properties();
    private final List<ZipFile> servers;
    private final String args;

    private GateAudit(String target, ZipFile mod, List<ZipFile> servers) throws IOException {
        this.servers = servers;
        try (var in = mod.getInputStream(mod.getEntry("fpu-symbols.properties"))) {
            names.load(in);
        }
        require(target.equals(names.getProperty("target")), "target mismatch");
        args = "(L" + type("ServerLevel") + ";L" + type("LivingEntity") + ";J)";
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new IllegalStateException(message);
    }

    private String type(String key) {
        return Objects.requireNonNull(names.getProperty(key), key);
    }

    private String member(String key, String name) {
        return names.getProperty(key + "." + name, name);
    }

    private static ClassNode read(List<ZipFile> jars, String name) throws IOException {
        for (var jar : jars) {
            var entry = jar.getEntry(name + ".class");
            if (entry == null) continue;
            try (var in = jar.getInputStream(entry)) {
                var node = new ClassNode();
                new ClassReader(in).accept(node, ClassReader.SKIP_DEBUG);
                require(name.equals(node.name), "class name mismatch " + name);
                return node;
            }
        }
        throw new FileNotFoundException(name);
    }

    private static MethodNode method(ClassNode owner, String name, String desc, int flags) {
        var found = owner.methods.stream().filter(m -> m.name.equals(name) && m.desc.equals(desc)
                && (m.access & flags) == flags && (m.access & ACC_STATIC) == (flags & ACC_STATIC)).toList();
        require(found.size() == 1, "missing or ambiguous member " + owner.name + "." + name);
        return found.getFirst();
    }

    private static List<AbstractInsnNode> code(MethodNode method, int... opcodes) {
        var insns = Arrays.stream(method.instructions.toArray()).filter(i -> i.getOpcode() >= 0).toList();
        require(method.tryCatchBlocks.isEmpty() && Arrays.equals(opcodes,
                insns.stream().mapToInt(AbstractInsnNode::getOpcode).toArray()), "unexpected control flow " + method.name);
        return insns;
    }

    private static void call(AbstractInsnNode insn, String owner, String name, String desc) {
        require(insn instanceof MethodInsnNode m && m.owner.equals(owner) && m.name.equals(name)
                && m.desc.equals(desc), "unexpected call, expected " + owner + "." + name);
    }

    private static void locals(List<AbstractInsnNode> insns, int... slots) {
        require(Arrays.equals(slots, insns.stream().filter(i -> i instanceof VarInsnNode)
                .mapToInt(i -> ((VarInsnNode)i).var).toArray()), "unexpected argument order");
    }

    private static Handle lambda(AbstractInsnNode insn, String name, String desc) {
        var d = (InvokeDynamicInsnNode)insn;
        require(d.name.equals(name) && d.desc.equals(desc) && d.bsm.getOwner().equals("java/lang/invoke/LambdaMetafactory")
                && d.bsm.getName().equals("metafactory") && d.bsmArgs.length == 3, "unexpected lambda " + name);
        return (Handle)d.bsmArgs[1];
    }

    private static MethodNode body(ClassNode impl, Handle handle, String desc) {
        require(handle.getTag() == H_INVOKESTATIC && handle.getOwner().equals(impl.name)
                && handle.getDesc().equals(desc), "unexpected lambda body");
        return method(impl, handle.getName(), desc, ACC_STATIC);
    }

    private static AbstractInsnNode target(AbstractInsnNode branch) {
        AbstractInsnNode n = ((JumpInsnNode)branch).label;
        while (n.getOpcode() < 0) n = n.getNext();
        return n;
    }

    // Both paths must visit the same ordered list and project the same element from each entry.
    private void traversal() throws IOException {
        var list = read(servers, type("ShufflingList"));
        require(list.interfaces.contains("java/lang/Iterable"), "list is not iterable");
        String stream = "L" + STREAM + ";", iterator = "Ljava/util/Iterator;";
        String function = "Ljava/util/function/Function;", guava = "Lcom/google/common/base/Function;";
        var s = code(method(list, member("ShufflingList", "stream"), "()" + stream, ACC_PUBLIC),
                ALOAD, GETFIELD, INVOKEINTERFACE, INVOKEDYNAMIC, INVOKEINTERFACE, ARETURN);
        var i = code(method(list, "iterator", "()" + iterator, ACC_PUBLIC),
                ALOAD, GETFIELD, INVOKEINTERFACE, INVOKEDYNAMIC, INVOKESTATIC, ARETURN);
        var a = (FieldInsnNode)s.get(1);
        var b = (FieldInsnNode)i.get(1);
        require(a.owner.equals(list.name) && a.owner.equals(b.owner) && a.name.equals(b.name)
                && a.desc.equals("Ljava/util/List;") && a.desc.equals(b.desc), "different list source");
        call(s.get(2), "java/util/List", "stream", "()" + stream);
        call(i.get(2), "java/util/List", "iterator", "()" + iterator);
        require(lambda(s.get(3), "apply", "()" + function).equals(lambda(i.get(3), "apply", "()" + guava)),
                "different list projections");
        call(s.get(4), STREAM, "map", "(" + function + ")" + stream);
        call(i.get(4), "com/google/common/collect/Iterators", "transform", "(" + iterator + guava + ")" + iterator);
    }

    private void policy(ClassNode impl, String desc, boolean first) {
        require(impl.superName.equals(type(POLICY)), "wrong policy implementation");
        var apply = method(impl, member(POLICY, "apply"), desc, ACC_PUBLIC);
        var p = first
                ? code(apply, ALOAD, INVOKEDYNAMIC, INVOKEINTERFACE, ALOAD, ALOAD, LLOAD, INVOKEDYNAMIC,
                        INVOKEINTERFACE, INVOKEINTERFACE, POP, RETURN)
                : code(apply, ALOAD, INVOKEDYNAMIC, INVOKEINTERFACE, ALOAD, ALOAD, LLOAD, INVOKEDYNAMIC,
                        INVOKEINTERFACE, RETURN);
        locals(p, 1, 2, 3, 4);
        String filter = "(" + PREDICATE + ")L" + STREAM + ";";
        call(p.get(2), STREAM, "filter", filter);
        if (first) {
            call(p.get(7), STREAM, "filter", filter);
            call(p.get(8), STREAM, "findFirst", "()Ljava/util/Optional;");
        } else {
            call(p.get(7), STREAM, "forEach", "(" + CONSUMER + ")V");
        }

        String control = type("BehaviorControl"), status = type("Behavior$Status");
        var test = lambda(p.get(1), "test", "()" + PREDICATE);
        var t = code(body(impl, test, "(L" + control + ";)Z"), ALOAD, INVOKEINTERFACE, GETSTATIC,
                IF_ACMPNE, ICONST_1, GOTO, ICONST_0, IRETURN);
        locals(t, 0);
        call(t.get(1), control, member("BehaviorControl", "getStatus"), "()L" + status + ";");
        var field = (FieldInsnNode)t.get(2);
        require(field.owner.equals(status) && field.name.equals(member("Behavior$Status", "STOPPED"))
                && field.desc.equals("L" + status + ";") && target(t.get(3)) == t.get(6)
                && target(t.get(5)) == t.get(7), "wrong stopped predicate");

        var action = lambda(p.get(6), first ? "test" : "accept", args + (first ? PREDICATE : CONSUMER));
        var start = body(impl, action, args.substring(0, args.length() - 1) + "L" + control + ";)" + (first ? "Z" : "V"));
        var s = first ? code(start, ALOAD, ALOAD, ALOAD, LLOAD, INVOKEINTERFACE, IRETURN)
                      : code(start, ALOAD, ALOAD, ALOAD, LLOAD, INVOKEINTERFACE, POP, RETURN);
        locals(s, 4, 0, 1, 2);
        call(s.get(4), control, member("BehaviorControl", "tryStart"), args + "Z");
    }

    private void policies() throws IOException {
        var owner = read(servers, type(POLICY));
        require((owner.access & (ACC_PUBLIC | ACC_ENUM)) == (ACC_PUBLIC | ACC_ENUM), "inaccessible policy");
        String desc = "(L" + STREAM + ";" + args.substring(1) + "V";
        method(owner, member(POLICY, "apply"), desc, ACC_PUBLIC | ACC_ABSTRACT);
        var required = new HashSet<>(List.of(member(POLICY, "RUN_ONE"), member(POLICY, "TRY_ALL")));
        String impl = null;
        for (var i : method(owner, "<clinit>", "()V", ACC_STATIC).instructions) {
            if (i.getOpcode() == NEW) impl = ((TypeInsnNode)i).desc;
            if (!(i instanceof FieldInsnNode f) || f.getOpcode() != PUTSTATIC || !f.desc.equals("L" + owner.name + ";")) continue;
            int flags = ACC_PUBLIC | ACC_STATIC | ACC_FINAL | ACC_ENUM;
            require(impl != null && f.owner.equals(owner.name) && required.remove(f.name)
                    && owner.fields.stream().anyMatch(v -> v.name.equals(f.name) && v.desc.equals(f.desc)
                    && (v.access & flags) == flags), "unexpected policy constant");
            policy(read(servers, impl), desc, f.name.equals(member(POLICY, "RUN_ONE")));
            impl = null;
        }
        require(required.isEmpty(), "missing policy " + required);
    }

    private void requirements(ZipFile mod, ClassLoader loader) throws Exception {
        var behavior = read(servers, type("Behavior"));
        var helper = read(List.of(mod), REQUIREMENTS);
        String desc = "(L" + type("LivingEntity") + ";)Z", cache = "L" + REQUIREMENTS + ";";
        var scan = method(behavior, member("Behavior", "hasRequiredMemories"), desc, 0);
        var original = scan.instructions.toArray();
        var hooks = loader.loadClass("dev.fpu.bootstrap.RequirementsHooks");
        require(hooks.getClassLoader() == loader, "unpackaged RequirementsHooks on classpath");
        var install = hooks.getDeclaredMethod("install", ClassNode.class, Properties.class);
        install.setAccessible(true);
        require(Integer.valueOf(1).equals(install.invoke(null, behavior, names)), "missing requirements hook");
        var after = scan.instructions.toArray();
        require(after.length > original.length && Arrays.equals(original,
                Arrays.copyOfRange(after, after.length - original.length, after.length)), "fallback changed");
        var calls = new ArrayList<MethodInsnNode>();
        for (var i : scan.instructions) if (i instanceof MethodInsnNode c && c.owner.equals(REQUIREMENTS)) calls.add(c);
        String prepare = "(" + cache + "Ljava/util/Map;)" + cache;
        require(calls.size() == 2 && calls.getFirst().getOpcode() == INVOKESTATIC
                && calls.getLast().getOpcode() == INVOKEVIRTUAL, "requirements calls");
        call(calls.getFirst(), REQUIREMENTS, "prepare", prepare);
        call(calls.getLast(), REQUIREMENTS, "check", desc);
        var select = method(helper, "prepare", prepare, ACC_PUBLIC | ACC_STATIC);
        require(Arrays.stream(select.instructions.toArray()).anyMatch(i -> i instanceof TypeInsnNode t
                && t.getOpcode() == INSTANCEOF && t.desc.equals("com/google/common/collect/ImmutableMap")), "map guard");
        var check = method(helper, "check", desc, ACC_PUBLIC);
        var game = Arrays.stream(check.instructions.toArray()).filter(i -> i instanceof MethodInsnNode m
                && m.owner.startsWith("net/minecraft/")).toList();
        require(game.size() == 2 && game.stream().allMatch(i -> i.getOpcode() == INVOKEVIRTUAL), "live memory reads");
        call(game.getFirst(), type("LivingEntity"), member("LivingEntity", "getBrain"), "()L" + type("Brain") + ";");
        call(game.getLast(), type("Brain"), member("Brain", "checkMemory"),
                "(L" + type("MemoryModuleType") + ";L" + type("MemoryStatus") + ";)Z");
        try {
            install.invoke(null, behavior, names);
            throw new IllegalStateException("duplicate requirements transform accepted");
        } catch (InvocationTargetException e) {
            if (!(e.getCause() instanceof IllegalStateException)) throw e;
        }
    }

    private void transform(Path jar, ZipFile mod) throws Exception {
        var gate = read(servers, type("GateBehavior"));
        var loops = read(List.of(mod), LOOPS);
        try (var loader = new URLClassLoader(new URL[]{jar.toUri().toURL()}, GateAudit.class.getClassLoader())) {
            requirements(mod, loader);
            var hooks = loader.loadClass("dev.fpu.bootstrap.GateHooks");
            require(hooks.getClassLoader() == loader, "unpackaged GateHooks on classpath");
            var install = hooks.getDeclaredMethod("install", ClassNode.class, Properties.class);
            install.setAccessible(true);
            require(Integer.valueOf(4).equals(install.invoke(null, gate, names)), "wrong hook count");
            var start = method(gate, member("BehaviorControl", "tryStart"), args + "Z", ACC_PUBLIC);
            var counts = new HashMap<String,Integer>();
            for (var m : gate.methods) for (var i : m.instructions) {
                if (!(i instanceof MethodInsnNode c) || !c.owner.equals(LOOPS)) continue;
                require(c.getOpcode() == INVOKESTATIC, "invalid helper call");
                method(loops, c.name, c.desc, ACC_PUBLIC | ACC_STATIC);
                if (c.name.equals("start")) require(m == start && c.desc.equals("(L" + type(POLICY)
                        + ";L" + type("ShufflingList") + ";" + args.substring(1) + "V"), "wrong start hook");
                counts.merge(c.name, 1, Integer::sum);
            }
            require(counts.equals(Map.of("start", 1, "forEach", 2, "noneMatch", 1)), "wrong hooks " + counts);
            try {
                install.invoke(null, gate, names);
                throw new IllegalStateException("duplicate transform accepted");
            } catch (InvocationTargetException e) {
                if (!(e.getCause() instanceof IllegalStateException)) throw e;
            }
        }
    }

    private static Path one(Path dir, String suffix) throws IOException {
        try (var files = Files.walk(dir)) {
            var paths = files.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(suffix)).toList();
            require(paths.size() == 1, "expected one " + suffix + " in " + dir);
            return paths.getFirst();
        }
    }

    private static List<Path> servers(String loader, String mc) throws IOException {
        var dir = Path.of(".servers", loader + "-" + mc);
        if (loader.equals("fabric")) {
            if (!mc.startsWith("1.")) return List.of(dir.resolve("versions/" + mc + "/server-" + mc + ".jar"));
            String cache = ".fabric/remappedJars/minecraft-" + mc + "-0.20.1/server-intermediary.jar";
            var direct = dir.resolve(cache);
            if (Files.isRegularFile(direct)) return List.of(direct);
            try (var copies = Files.find(Path.of(".servers"), 2, (p, a) -> a.isDirectory())) {
                return List.of(copies.map(p -> p.resolve(cache)).filter(Files::isRegularFile).sorted().findFirst()
                        .orElseThrow(() -> new FileNotFoundException(direct.toString())));
            }
        }
        var lib = dir.resolve("libraries/net");
        if (!mc.startsWith("1.")) return List.of(one(lib.resolve("neoforged/minecraft-server-patched"), ".jar"));
        return List.of(one(lib.resolve(loader.equals("forge") ? "minecraftforge/forge" : "neoforged/neoforge"), "-server.jar"),
                one(lib.resolve("minecraft/server"), "-srg.jar"));
    }

    public static void main(String[] args) throws Exception {
        var output = Path.of(args.length > 0 ? args[0] : "build/gate-audit.csv");
        String version = args.length > 1 ? args[1] : "0.6.0";
        var libraries = Path.of(args.length > 2 ? args[2] : "build/libs");
        var rows = new ArrayList<String>();
        rows.add("target,sha256,gateHooks,runOne,tryAll,sameTraversal,requirementsHook,originalFallback,duplicateRejected");
        for (String mc : List.of("1.20.1", "1.21.1", "26.1.2", "26.4.1", "26.4")) {
            for (String loader : List.of(mc.equals("1.20.1") ? "forge" : "neoforge", "fabric")) {
                String target = loader + "-" + mc;
                var jar = libraries.resolve("fastpathfindingupdates-" + target + "-" + version + ".jar");
                var servers = new ArrayList<ZipFile>();
                try (var mod = new ZipFile(jar.toFile())) {
                    for (var path : servers(loader, mc)) servers.add(new ZipFile(path.toFile()));
                    var audit = new GateAudit(target, mod, servers);
                    audit.traversal();
                    audit.policies();
                    audit.transform(jar, mod);
                    var hash = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar));
                    rows.add(target + "," + HexFormat.of().formatHex(hash) + ",4,1,1,1,1,1,1");
                    System.out.println("PASS " + target);
                } catch (Exception e) {
                    throw new IllegalStateException("Gate audit failed for " + target, e);
                } finally {
                    for (var server : servers) server.close();
                }
            }
        }
        Files.createDirectories(output.toAbsolutePath().getParent());
        Files.write(output, rows);
    }
}
