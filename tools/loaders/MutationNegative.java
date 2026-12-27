import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/**
 * JDK 25, from the repository root after building the release jars:
 * java -cp ".cache/deps/*" tools/loaders/MutationNegative.java
 * Only the packaged transform is loaded. All damaged classes stay in memory.
 */
class MutationNegative {
    private static final String DEFAULT_VERSION = "0.6.0";
    private static final List<String> KINDS = List.of("position", "mount", "dismount", "add", "remove",
            "moveTo", "recomputePath", "stop", "nextNodeIndex", "replaceNode", "truncateNodes");
    private final Map<String,Integer> rejected = new HashMap<>();
    private final Properties names = new Properties();
    private final Object transform;
    private final Method install;
    private int duplicateRejections;

    private MutationNegative(String target, URLClassLoader loader) throws Exception {
        try (var in = loader.findResource("fpu-symbols.properties").openStream()) { names.load(in); }
        Audit.require(target.equals(names.getProperty("target")), "wrong release jar for " + target);
        var type = loader.loadClass("dev.fpu.bootstrap.MutationHooks");
        Audit.require(type.getClassLoader() == loader, "transform must come from the release jar");
        var ctor = type.getDeclaredConstructor(Properties.class);
        ctor.setAccessible(true);
        transform = ctor.newInstance(names);
        install = type.getDeclaredMethod("install", ClassNode.class);
        install.setAccessible(true);
    }

    @SuppressWarnings("unchecked")
    private static List<Path> servers(String target) throws ReflectiveOperationException {
        // Keep the overlay order and Fabric intermediary cache selection identical to Audit.
        var lookup = Audit.class.getDeclaredMethod("servers", String.class);
        lookup.setAccessible(true);
        return (List<Path>)lookup.invoke(null, target);
    }

    private ClassNode readServerClass(List<ZipFile> jars, String key) throws IOException {
        String name = names.getProperty(key);
        for (var jar : jars) {
            var entry = jar.getEntry(name + ".class");
            if (entry == null) continue;
            try (var in = jar.getInputStream(entry)) {
                var node = new ClassNode();
                new ClassReader(in).accept(node, ClassReader.SKIP_DEBUG);
                Audit.require(node.name.equals(name), "wrong server class " + name);
                return node;
            }
        }
        throw new IllegalStateException("missing server class " + key);
    }

    private static ClassNode copy(ClassNode pristine) {
        var node = new ClassNode();
        pristine.accept(node);
        return node;
    }

    private static int invalidations(ClassNode node) {
        int count = 0;
        for (var method : node.methods) for (var i : method.instructions) {
            if (i instanceof MethodInsnNode call && call.owner.equals("dev/fpu/Changes")
                    && call.name.startsWith("invalidate") && call.desc.equals("()V") && call.getOpcode() == INVOKESTATIC)
                count++;
        }
        return count;
    }

    private void expectFailure(ClassNode node, String reason, int existing) throws ReflectiveOperationException {
        try {
            install.invoke(transform, node);
            throw new AssertionError("transform accepted " + node.name + " with " + reason);
        } catch (InvocationTargetException e) {
            var cause = e.getCause();
            if (!(cause instanceof IllegalStateException) ||
                    !cause.getMessage().startsWith("FPU unexpected mutation bytecode: " + reason)) throw e;
            Audit.require(invalidations(node) == existing, "partial transformation of " + node.name);
        }
    }

    private record Site(String kind, String diagnostic) {}
    private Site site(String key, MethodNode method, AbstractInsnNode i) {
        if (i instanceof FieldInsnNode field && i.getOpcode() == PUTFIELD && field.owner.equals(names.getProperty(key))) {
            String name = field.name;
            if (key.equals("Entity") && !method.name.equals("<init>")) {
                if (name.equals(names.getProperty("Entity.position", "position"))) return new Site("position", "Entity.position ");
                if (name.equals(names.getProperty("Entity.vehicle", "vehicle"))) {
                    String kind = method.desc.equals("()V") ? "dismount" : "mount";
                    return new Site(kind, "Entity.vehicle " + kind + " ");
                }
            }
            if (key.equals("PathNavigation") && name.equals(names.getProperty("PathNavigation.path", "path"))) {
                String kind = method.name.equals(names.getProperty("PathNavigation.recomputePath", "recomputePath"))
                        ? "recomputePath" : method.desc.equals("()V") ? "stop" : "moveTo";
                return new Site(kind, "PathNavigation." + kind + " ");
            }
            if (key.equals("Path") && name.equals(names.getProperty("Path.nextNodeIndex", "nextNodeIndex")))
                return new Site("nextNodeIndex", "Path.nextNodeIndex ");
        }
        if (i instanceof MethodInsnNode call && call.getOpcode() == INVOKEINTERFACE) {
            if (key.equals("ServerLevel$EntityCallbacks") && call.owner.equals("java/util/Set")
                    && (call.name.equals("add") || call.name.equals("remove")))
                return new Site(call.name, "navigatingMobs use in ");
            if (key.equals("Path") && call.owner.equals("java/util/List")) {
                if (call.name.equals("set")) return new Site("replaceNode", "Path.replaceNode ");
                if (call.name.equals("clear")) return new Site("truncateNodes", "Path.truncateNodes ");
            }
        }
        return null;
    }

    private void verifyRemoval(ClassNode pristine, ClassNode positive) throws ReflectiveOperationException {
        int cleanups = 0;
        for (int m = 0; m < positive.methods.size(); m++) {
            var method = positive.methods.get(m);
            for (var i : method.instructions) {
                if (!(i instanceof MethodInsnNode hook) || !hook.name.equals("fpu$onMobUntracked")) continue;
                var swap = i.getPrevious();
                var invalidate = swap.getPrevious();
                var remove = invalidate.getPrevious();
                var field = remove.getPrevious().getPrevious();
                Audit.require(hook.getOpcode() == INVOKEINTERFACE && hook.owner.equals("dev/fpu/WorldState$Access")
                        && hook.desc.equals("()V") && swap.getOpcode() == SWAP
                        && invalidate instanceof MethodInsnNode change && change.owner.equals("dev/fpu/Changes")
                        && change.name.equals("invalidate") && change.getOpcode() == INVOKESTATIC
                        && remove instanceof MethodInsnNode call && call.owner.equals("java/util/Set")
                        && call.name.equals("remove") && remove.getPrevious().getOpcode() == ALOAD
                        && field instanceof FieldInsnNode set && set.getOpcode() == GETFIELD
                        && set.owner.equals(names.getProperty("ServerLevel")) && field.getPrevious().getOpcode() == DUP
                        && method.maxStack > pristine.methods.get(m).maxStack, "wrong level cleanup sequence");
                cleanups++;
            }
        }
        Audit.require(cleanups == 1, "expected one world cleanup after Set.remove");
        var damaged = copy(pristine);
        for (var method : damaged.methods) for (var i : method.instructions) {
            if (!(i instanceof MethodInsnNode call) || !call.owner.equals("java/util/Set") || !call.name.equals("remove"))
                continue;
            method.instructions.insertBefore(i, new LabelNode());
            expectFailure(damaged, "navigatingMobs.remove control flow in ", 0);
            return;
        }
        throw new AssertionError("missing Set.remove in pristine callbacks");
    }

    private void verifyClass(ClassNode pristine, String key) throws ReflectiveOperationException {
        var positive = copy(pristine);
        int count = (int)install.invoke(transform, positive);
        Audit.require(count > 0 && count == invalidations(positive), "broken positive control " + key);
        if (key.equals("ServerLevel$EntityCallbacks")) verifyRemoval(pristine, positive);
        expectFailure(positive, "duplicate installation on " + pristine.name, count);
        duplicateRejections++;
        int deletions = 0;
        for (int m = 0; m < pristine.methods.size(); m++) {
            var method = pristine.methods.get(m);
            for (var i : method.instructions) {
                var site = site(key, method, i);
                if (site == null) continue;
                var damaged = copy(pristine);
                var code = damaged.methods.get(m).instructions;
                code.remove(code.get(method.instructions.indexOf(i)));
                expectFailure(damaged, site.diagnostic, 0);
                rejected.merge(site.kind, 1, Integer::sum);
                deletions++;
            }
        }
        Audit.require(deletions == count, "incomplete deletion sweep " + key);
    }

    private String run(String target, Path jar) throws Exception {
        var servers = new ArrayList<ZipFile>();
        try {
            for (var path : servers(target)) servers.add(new ZipFile(path.toFile()));
            for (var key : List.of("Entity", "ServerLevel$EntityCallbacks", "PathNavigation", "Path"))
                verifyClass(readServerClass(servers, key), key);
        } finally { for (var zip : servers) zip.close(); }

        int indices = target.endsWith("-1.20.1") ? 3 : 4;
        var counts = KINDS.stream().map(kind -> rejected.getOrDefault(kind, 0)).toList();
        Audit.require(counts.equals(List.of(1, 1, 1, 1, 1, 2, 2, 1, indices, 1, 1)) && duplicateRejections == 4,
                target + " unexpected rejection counts " + counts);
        int deletions = counts.stream().mapToInt(Integer::intValue).sum();
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar)));
        System.out.println(target + " rejected " + deletions + " missing writes and " + duplicateRejections + " repeated installs");
        return String.join(",", target, sha, String.join(",", counts.stream().map(Object::toString).toList()),
                Integer.toString(deletions), Integer.toString(duplicateRejections));
    }

    public static void main(String[] args) throws Exception {
        String version = args.length > 1 ? args[1] : DEFAULT_VERSION;
        var rows = new ArrayList<String>();
        rows.add("target,sha256," + String.join(",", KINDS) + ",missingWritesRejected,repeatedInstallsRejected");
        for (var game : List.of("1.20.1", "1.21.1", "26.1.2", "26.4.1", "26.4")) {
            for (var platform : List.of(game.equals("1.20.1") ? "forge" : "neoforge", "fabric")) {
                var target = platform + "-" + game;
                var jar = Path.of("build/libs/fastpathfindingupdates-" + target + "-" + version + ".jar");
                try (var loader = new URLClassLoader(new URL[]{jar.toUri().toURL()}, MutationNegative.class.getClassLoader())) {
                    rows.add(new MutationNegative(target, loader).run(target, jar));
                }
            }
        }
        var csv = Path.of(args.length > 0 ? args[0] : "evidence/mutations/negatives.csv");
        Files.createDirectories(csv.toAbsolutePath().getParent());
        Files.write(csv, rows);
    }
}
