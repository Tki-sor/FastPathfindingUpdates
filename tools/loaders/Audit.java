import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.ZipFile;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.*;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/** Offline verification against the actual installed server classes. Does not load Minecraft. */
class Audit extends Remapper {
    private final Map<String, ClassNode> classes = new HashMap<>();
    private final Set<String> fields = new HashSet<>(), methods = new HashSet<>(), types = new HashSet<>();
    private final List<ZipFile> jars;
    private final Properties symbols = new Properties();
    private final Set<String> mixins = new HashSet<>();
    private static final Map<String,String> HOT = Map.of(
            "BrainMixin", "net/minecraft/world/entity/ai/Brain",
            "RequirementsMixin", "net/minecraft/world/entity/ai/behavior/Behavior",
            "LegacyMemoryMixin", "net/minecraft/world/entity/ai/Brain",
            "VoxelShapeMixin", "net/minecraft/world/phys/shapes/VoxelShape",
            "BlockCollisionsMixin", "net/minecraft/world/level/BlockCollisions",
            "CompetitorMixin", "net/minecraft/world/entity/ai/behavior/PoiCompetitorScan",
            "GateBehaviorMixin", "net/minecraft/world/entity/ai/behavior/GateBehavior");
    private final boolean legacy;
    private boolean ported, oldMemory, refined;
    private int overwrites, registrations, memoryHooks;
    private String hotTarget(String mixin) {
        String owner = HOT.get(mixin);
        return symbols.getProperty(owner.substring(owner.lastIndexOf('/')+1), owner);
    }
    private int shadows, heads, returns, hooks, negatives;
    private int fastHooks, entityWrites, callbackWrites, navigationWrites, pathWrites;
    private String tick;

    Audit(List<ZipFile> jars, boolean legacy) {
        super(ASM9);
        this.jars = jars;
        this.legacy = legacy;
    }
    static void require(boolean ok, String msg) {
        if (!ok) throw new IllegalStateException(msg);
    }
    private ClassNode read(String name) {
        return classes.computeIfAbsent(name, key -> {
            for (var zip : jars) {
                var entry = zip.getEntry(key + ".class");
                if (entry == null) continue;
                try (var stream = zip.getInputStream(entry)) {
                    var c = new ClassNode();
                    new ClassReader(stream).accept(c, ClassReader.SKIP_DEBUG);
                    require(c.name.equals(key), "wrong class " + key);
                    return c;
                } catch (IOException e) { throw new UncheckedIOException(e); }
            }
            throw new IllegalStateException("class not found " + key);
        });
    }
    private static boolean game(String name) { return name != null && name.startsWith("net/minecraft/"); }
    private static boolean linked(String name) { return game(name) || name.startsWith("dev/fpu/"); }
    @Override public String map(String name) {
        if (game(name)) {
            require(!name.startsWith("net/minecraft/client/"), "client reference " + name);
            read(name);
            types.add(name);
        }
        return name;
    }
    private Integer resolve(String owner, String name, String desc, boolean method) {
        if (owner == null || !linked(owner)) return null;
        var c = read(owner);
        if (method) {
            for (var m : c.methods) if (m.name.equals(name) && m.desc.equals(desc)) return m.access;
        } else {
            for (var f : c.fields) if (f.name.equals(name) && f.desc.equals(desc)) return f.access;
        }
        var inherited = resolve(c.superName, name, desc, method);
        if (inherited != null) return inherited;
        for (var intf : c.interfaces) {
            var found = resolve(intf, name, desc, method);
            if (found != null) return found;
        }
        return null;
    }
    private void checkMember(String owner, String name, String desc, boolean method, boolean isStatic) {
        var key = owner + "." + name + desc;
        var access = resolve(owner, name, desc, method);
        require(access != null, "unresolved " + key);
        require((access & ACC_PUBLIC) != 0 && ((access & ACC_STATIC) != 0) == isStatic, "incompatible access " + key);
        if (game(owner)) (method ? methods : fields).add(key);
    }
    private static AnnotationNode annotation(List<AnnotationNode> annotations, String kind) {
        if (annotations != null)
            for (var a : annotations) if (a.desc.endsWith("/" + kind + ";")) return a;
        return null;
    }
    private static Object attr(AnnotationNode annotation, String key) {
        for (int i = 0; i < annotation.values.size(); i += 2)
            if (annotation.values.get(i).equals(key)) return annotation.values.get(i + 1);
        throw new IllegalStateException("missing annotation attribute " + key);
    }
    private static Object only(AnnotationNode annotation, String key) {
        var list = (List<?>)attr(annotation, key);
        require(list.size() == 1, "expected one " + key);
        return list.get(0);
    }
    private void checkMixin(ClassNode mixin) {
        var a = annotation(mixin.invisibleAnnotations, "Mixin");
        if (a == null) return;
        String name = mixin.name.substring(mixin.name.lastIndexOf('/') + 1);
        String expected = switch (name) {
            case "LevelMixin" -> "ServerLevel";
            case "EntityMixin" -> "Entity";
            case "CallbacksMixin" -> "ServerLevel$EntityCallbacks";
            case "NavigationMixin" -> "PathNavigation";
            case "PathMixin" -> "Path";
            case "TickMixin" -> "MinecraftServer";
            default -> hotTarget(name);
        };
        String className;
        if (a.values.contains("targets")) {
            String dotted = (String)only(a, "targets");
            require(!dotted.contains("/") && Boolean.FALSE.equals(attr(a, "remap")),
                    "expected an unmapped dotted callback target " + dotted);
            className = dotted.replace('.', '/');
        } else className = ((Type)only(a, "value")).getInternalName();
        var target = read(className);
        require(mixins.add(name) && target.name.equals(symbols.getProperty(expected, expected)), "wrong mixin target " + name);
        for (var f : mixin.fields) if (annotation(f.visibleAnnotations, "Shadow") != null) {
            var match = target.fields.stream().filter(t -> t.name.equals(f.name) && t.desc.equals(f.desc)).toList();
            require(match.size() == 1, "shadow " + target.name + "." + f.name + f.desc);
            int access = match.getFirst().access;
            require(((access ^ f.access) & ACC_STATIC) == 0, "shadow static mismatch " + f.name);
            require(((access & ACC_FINAL) != 0) == (annotation(f.visibleAnnotations, "Final") != null),
                    "shadow final mismatch " + f.name);
            shadows++;
        }
        for (var m : mixin.methods) {
            if (annotation(m.visibleAnnotations, "Overwrite") != null) {
                require(name.equals("BrainMixin") && target.methods.stream().filter(t -> t.name.equals(m.name)
                        && t.desc.equals(m.desc) && (t.access & ACC_STATIC) == 0).count() == 1, "overwrite " + m.name);
                overwrites++;
            }
            var inject = annotation(m.visibleAnnotations, "Inject");
            if (name.equals("LegacyMemoryMixin")) {
                var redirect = annotation(m.visibleAnnotations, "Redirect");
                if (inject != null || redirect != null) verifyLegacySite(target,inject != null ? inject : redirect,redirect != null);
                continue;
            }
            if (inject == null) continue;
            String selector = (String)only(inject, "method");
            if (name.equals("BrainMixin")) {
                require(Set.of(symbols.getProperty("Brain.register","addActivity"),
                                symbols.getProperty("Brain.removeAllBehaviors","removeAllBehaviors")).contains(selector)
                        && target.methods.stream().filter(t -> t.name.equals(selector)).count() == 1
                        && attr(inject,"require").equals(1) && attr(inject,"allow").equals(1)
                        && attr((AnnotationNode)only(inject,"at"),"value").equals("HEAD"), "brain invalidation " + selector);
                registrations++;
                continue;
            }
            tick = symbols.getProperty("MinecraftServer.tickServer", "tickServer");
            require(target.name.equals(symbols.getProperty("MinecraftServer")) &&
                    selector.equals(tick + "(Ljava/util/function/BooleanSupplier;)V"), "wrong tick target " + selector);
            var sites = target.methods.stream().filter(t -> selector.equals(t.name + t.desc)).toList();
            require(sites.size() == 1 && (sites.getFirst().access & ACC_STATIC) == 0, "tick lookup " + selector);
            require((m.access & ACC_STATIC) == 0 && m.desc.equals("(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V")
                    && attr(inject, "require").equals(1), "tick handler " + m.name);
            var at = (AnnotationNode)only(inject, "at");
            switch ((String)attr(at, "value")) {
                case "HEAD" -> heads++;
                case "RETURN" -> {
                    for (var i : sites.getFirst().instructions) if (i.getOpcode() == RETURN) returns++;
                }
                default -> throw new IllegalStateException("unexpected tick injection");
            }
        }
    }
    private void verifyLegacySite(ClassNode brain,AnnotationNode hook,boolean redirect) {
        String method = (String)only(hook,"method");
        var matches = brain.methods.stream().filter(m -> m.name.equals(method)).toList();
        require(matches.size()==1 && attr(hook,"require").equals(1) && attr(hook,"allow").equals(1), "legacy selector " + method);
        var at = (AnnotationNode)(attr(hook,"at") instanceof List<?> ? only(hook,"at") : attr(hook,"at"));
        String key = Map.of("getMemory","get","setMemoryInternal","put","clearMemories","HEAD","getMemories","HEAD")
                .entrySet().stream().filter(e -> method.equals(symbols.getProperty("Brain."+e.getKey(),e.getKey())))
                .findFirst().orElseThrow().getValue();
        require(redirect == key.equals("get"), "unexpected memory redirect");
        if (key.equals("HEAD")) require(attr(at,"value").equals("HEAD"), "memory invalidation heading");
        else {
            int count=0;
            for (var i:matches.getFirst().instructions) if (i instanceof MethodInsnNode m &&
                    m.owner.equals("java/util/Map") && m.name.equals(key)
                    && attr(at,"target").equals("L"+m.owner+";"+m.name+m.desc)) count++;
            require(count==1 && attr(at,"value").equals("INVOKE"), "legacy memory map call " + key);
        }
        memoryHooks++;
    }
    private void checkReferences(ClassNode c) {
        c.accept(new ClassRemapper(new ClassWriter(0), this));
        for (var method : c.methods) for (var insn : method.instructions) {
            int op = insn.getOpcode();
            if (insn instanceof FieldInsnNode f && game(f.owner))
                checkMember(f.owner, f.name, f.desc, false, op == GETSTATIC || op == PUTSTATIC);
            if (insn instanceof MethodInsnNode m && game(m.owner))
                checkMember(m.owner, m.name, m.desc, true, op == INVOKESTATIC);
        }
    }
    private void rejectBadAnchor(ClassNode level, Object transform, java.lang.reflect.Method install, boolean duplicate)
            throws ReflectiveOperationException {
        var copy = new ClassNode();
        level.accept(copy);
        var update = copy.methods.stream().filter(m -> m.name.equals(symbols.getProperty("ServerLevel.sendBlockUpdated",
                "sendBlockUpdated")) && m.desc.startsWith("(L" + symbols.getProperty("BlockPos") + ";")).findFirst().orElseThrow();
        for (var i : update.instructions) if (i instanceof MethodInsnNode call && call.owner.equals("java/util/Set")
                && call.name.equals("iterator")) {
            if (duplicate) update.instructions.insert(i, i.clone(Map.of()));
            else update.instructions.remove(i);
            break;
        }
        try {
            install.invoke(transform, copy);
            throw new IllegalStateException("transform accepted a broken iterator anchor");
        } catch (java.lang.reflect.InvocationTargetException e) {
            var cause = e.getCause();
            if (!(cause instanceof IllegalStateException) ||
                    !cause.getMessage().contains(duplicate ? "duplicate iterator" : "missing java/util/Set.iterator")) throw e;
            negatives++;
        }
    }
    private String ref(String key) {
        return "L" + Objects.requireNonNull(symbols.getProperty(key), key) + ";";
    }
    private String writeSite(String key, MethodNode method, AbstractInsnNode i) {
        if (i instanceof FieldInsnNode f && f.getOpcode() == PUTFIELD && f.owner.equals(symbols.getProperty(key))) {
            if (key.equals("Entity") && !method.name.equals("<init>")) {
                if (f.name.equals(symbols.getProperty("Entity.position", "position")) && f.desc.equals(ref("Vec3"))) return "position";
                if (f.name.equals(symbols.getProperty("Entity.vehicle", "vehicle")) && f.desc.equals(ref("Entity"))) return "vehicle";
            }
            if (key.equals("PathNavigation") && f.name.equals(symbols.getProperty("PathNavigation.path", "path"))
                    && f.desc.equals(ref("Path"))) return "path";
            if (key.equals("Path") && f.name.equals(symbols.getProperty("Path.nextNodeIndex", "nextNodeIndex"))
                    && f.desc.equals("I")) return "index";
        }
        if (i instanceof MethodInsnNode call && call.getOpcode() == INVOKEINTERFACE) {
            if (key.equals("ServerLevel$EntityCallbacks") && call.owner.equals("java/util/Set")
                    && call.desc.equals("(Ljava/lang/Object;)Z") && (call.name.equals("add") || call.name.equals("remove")))
                return call.name;
            if (key.equals("Path") && call.owner.equals("java/util/List")) {
                if (call.name.equals("set") && call.desc.equals("(ILjava/lang/Object;)Ljava/lang/Object;")) return "set";
                if (call.name.equals("clear") && call.desc.equals("()V")) return "clear";
            }
        }
        return null;
    }
    private int mutationRun(Object transform, java.lang.reflect.Method install, String key, Map<String,Integer> expected)
            throws ReflectiveOperationException {
        var node = new ClassNode();
        read(symbols.getProperty(key)).accept(node);
        int reported = (int)install.invoke(transform, node);
        var actual = new TreeMap<String,Integer>();
        int calls = 0;
        for (var method : node.methods) for (var i : method.instructions) {
            var kind = writeSite(key, method, i);
            if (kind != null) {
                actual.merge(kind, 1, Integer::sum);
                String hook = switch (kind) {
                    case "position", "index", "clear", "set" -> "invalidateGeometry";
                    case "path" -> "invalidateRoutes";
                    default -> "invalidate";
                };
                var next = i.getNext();
                while (next != null && next.getOpcode() < 0) next = next.getNext();
                require(next instanceof MethodInsnNode call && call.getOpcode() == INVOKESTATIC
                        && call.owner.equals("dev/fpu/Changes") && call.name.equals(hook)
                        && call.desc.equals("()V"), "missing invalidation after " + key + "." + method.name + " " + kind);
            }
            if (i instanceof MethodInsnNode call && call.owner.equals("dev/fpu/Changes") && call.name.startsWith("invalidate")) {
                checkMember(call.owner, call.name, call.desc, true, true);
                calls++;
            }
        }
        require(actual.equals(expected), key + " write sites " + actual + " expected " + expected);
        int total = expected.values().stream().mapToInt(Integer::intValue).sum();
        require(reported == total && calls == total, key + " reported " + reported + " invalidations " + calls + " expected " + total);
        return total;
    }
    private void checkMutations(ClassLoader loader) throws ReflectiveOperationException {
        var cls = loader.loadClass("dev.fpu.bootstrap.MutationHooks");
        require(cls.getClassLoader() == loader, "mutation transform came from another jar");
        var constructor = cls.getDeclaredConstructor(Properties.class);
        var install = cls.getDeclaredMethod("install", ClassNode.class);
        constructor.setAccessible(true);
        install.setAccessible(true);
        var transform = constructor.newInstance(symbols);
        entityWrites = mutationRun(transform, install, "Entity", Map.of("position", 1, "vehicle", 2));
        callbackWrites = mutationRun(transform, install, "ServerLevel$EntityCallbacks", Map.of("add", 1, "remove", 1));
        navigationWrites = mutationRun(transform, install, "PathNavigation", Map.of("path", 5));
        int indexWrites = symbols.getProperty("target").endsWith("-1.20.1") ? 3 : 4;
        pathWrites = mutationRun(transform, install, "Path", Map.of("index", indexWrites, "set", 1, "clear", 1));
    }
    private int checkQueryHooks(ClassNode level, boolean fast) {
        String update = symbols.getProperty("ServerLevel.sendBlockUpdated", "sendBlockUpdated");
        String desc = "(" + ref("BlockPos") + ref("BlockState") + ref("BlockState") + "I)V";
        String fastDesc = "(Ljava/util/Set;" + ref("ServerLevel") + ref("BlockPos") + ")Ljava/util/Iterator;";
        var names = new ArrayList<String>();
        for (var m : level.methods) for (var i : m.instructions) if (i instanceof MethodInsnNode call) {
            boolean target = m.name.equals(update) && m.desc.equals(desc);
            require(!(target && call.owner.equals("java/util/Set") && call.name.equals("iterator")), "unreplaced Set.iterator");
            if (!call.owner.equals("dev/fpu/Query")) continue;
            require(target, "query hook outside " + update);
            if (fast) require(call.getOpcode() == INVOKESTATIC && call.desc.equals(fastDesc), "unexpected fast hook " + call.desc);
            checkMember(call.owner, call.name, call.desc, true, call.getOpcode() == INVOKESTATIC);
            names.add(call.name);
        }
        var expected = fast ? List.of("fast") : List.of("open","iterator","checked","selected","finished");
        require(names.equals(expected), "hook order " + names + " expected " + expected);
        return names.size();
    }
    private void dryRun(Path jar) throws ReflectiveOperationException, IOException {
        // Use exactly the transform bundled in this artifact on a private in-memory ClassNode.
        var level = read(symbols.getProperty("ServerLevel"));
        try (var loader = new URLClassLoader(new URL[]{jar.toUri().toURL()}, Audit.class.getClassLoader())) {
            var cls = loader.loadClass("dev.fpu.bootstrap.LoopHooks");
            require(cls.getClassLoader() == loader, "transform came from another jar");
            var constructor = cls.getDeclaredConstructor(Properties.class);
            var install = cls.getDeclaredMethod("install", ClassNode.class);
            constructor.setAccessible(true);
            install.setAccessible(true);
            Object transform = constructor.newInstance(symbols);
            rejectBadAnchor(level, transform, install, false);
            rejectBadAnchor(level, transform, install, true);
            if (!legacy) {
                if (mixins.contains("BrainMixin")) {
                    checkHot(loader, "CollisionHooks", "BlockCollisionsMixin", 7);
                    checkHot(loader, "GateHooks", "GateBehaviorMixin", refined ? 4 : 3);
                    if (refined) checkHot(loader, "RequirementsHooks", "RequirementsMixin", 1);
                    if (refined) checkHot(loader, "ShapeHooks", level, 1);
                    checkHot(loader, "CompetitorHooks", "CompetitorMixin", 6);
                }
                var fast = new ClassNode();
                level.accept(fast);
                var fastInstall = cls.getDeclaredMethod("install", ClassNode.class, boolean.class);
                fastInstall.setAccessible(true);
                fastInstall.invoke(transform, fast, true);
                fastHooks = checkQueryHooks(fast, true);
                if (refined) checkHot(loader, "PendingHooks", fast, 3);
                checkMutations(loader);
            }
            install.invoke(transform, level);
            hooks = checkQueryHooks(level, false);
            if (refined) checkHot(loader, "PendingHooks", level, 3);
        }
    }
    private void checkHot(ClassLoader loader,String name,String mixin,int count) throws ReflectiveOperationException {
        var copy = new ClassNode();
        read(mixin.equals("LevelMixin") ? symbols.getProperty("ServerLevel") : hotTarget(mixin)).accept(copy);
        checkHot(loader,name,copy,count);
    }
    private void checkHot(ClassLoader loader,String name,ClassNode copy,int count) throws ReflectiveOperationException {
        var transform = loader.loadClass("dev.fpu.bootstrap." + name);
        var installer = ported ? transform.getDeclaredMethod("install", ClassNode.class, Properties.class)
                : transform.getDeclaredMethod("install", ClassNode.class);
        Object[] args = ported ? new Object[]{copy,symbols} : new Object[]{copy};
        installer.setAccessible(true);
        require(installer.invoke(null,args).equals(count), name + " anchors");
        for (var m : copy.methods) for (var i : m.instructions) {
            if (i instanceof MethodInsnNode c && c.owner.startsWith("dev/fpu/hot/"))
                checkMember(c.owner,c.name,c.desc,true,c.getOpcode()==INVOKESTATIC);
        }
        try {
            installer.invoke(null,args);
            throw new IllegalStateException("duplicate accepted " + name);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (!(e.getCause() instanceof IllegalStateException)) throw e;
        }
    }
    private void requireInherited(String owner, String base, String name, String descriptor) {
        String expected = symbols.getProperty(base);
        String mapped = symbols.getProperty(base + "." + name, name);
        requireInheritedMember(owner, expected, mapped, descriptor);
    }
    private void requireInheritedMember(String owner, String expected, String mapped, String descriptor) {
        while (game(owner) && !owner.equals(expected)) {
            var c = read(owner);
            require(c.methods.stream().noneMatch(m -> m.name.equals(mapped) && m.desc.equals(descriptor)),
                    owner + " overrides " + mapped);
            owner = c.superName;
        }
        require(Objects.equals(owner, expected), "not a " + expected);
        require(resolve(expected, mapped, descriptor, true) != null, "missing " + mapped + descriptor);
    }
    private List<AbstractInsnNode> body(String owner, String name, String desc) {
        var found = read(owner).methods.stream().filter(m -> m.name.equals(name) && m.desc.equals(desc)).toList();
        require(found.size() == 1 && found.getFirst().tryCatchBlocks.isEmpty(),
                "missing or unexpected method " + owner + "." + name + desc);
        return Arrays.stream(found.getFirst().instructions.toArray()).filter(i -> i.getOpcode() >= 0).toList();
    }
    private static boolean self(AbstractInsnNode i) {
        return i instanceof VarInsnNode v && v.getOpcode() == ALOAD && v.var == 0;
    }
    private boolean vehicleRead(AbstractInsnNode i) {
        return i instanceof FieldInsnNode f && f.getOpcode() == GETFIELD && f.owner.equals(symbols.getProperty("Entity"))
                && f.name.equals(symbols.getProperty("Entity.vehicle", "vehicle")) && f.desc.equals(ref("Entity"));
    }
    private static boolean jumpsTo(AbstractInsnNode i, int opcode, AbstractInsnNode target) {
        if (!(i instanceof JumpInsnNode jump) || i.getOpcode() != opcode) return false;
        AbstractInsnNode next = jump.label;
        while (next != null && next.getOpcode() < 0) next = next.getNext();
        return next == target;
    }
    private String verifyPassiveVehicle(ZipFile mod, String target) throws IOException {
        var resource = mod.getEntry("fpu-passive-vehicles.txt");
        if (resource == null) {
            require(!refined, "missing fpu-passive-vehicles.txt for " + target);
            return null;
        }
        String cart = target.startsWith("fabric-1.") ? "net/minecraft/class_1695"
                : "net/minecraft/world/entity/" + (target.contains("-1.") ? "vehicle/" : "vehicle/minecart/") + "Minecart";
        try (var in = mod.getInputStream(resource)) {
            var names = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).lines().toList();
            require(names.equals(List.of(cart.replace('/', '.'))), "expected only ordinary minecart " + target);
        }
        String entity = symbols.getProperty("Entity");
        String vehicle = "()" + ref("Entity");
        var getter = body(entity, symbols.getProperty("Entity.getVehicle", "getVehicle"), vehicle);
        require(getter.size() == 3 && self(getter.get(0)) && vehicleRead(getter.get(1))
                && getter.get(2).getOpcode() == ARETURN, "unexpected getVehicle " + target);
        // Follow the actual calls so that the two control method names need
        // no hard-coded intermediary or SRG mappings.
        var nav = body(symbols.getProperty("Mob"), symbols.getProperty("Mob.getNavigation", "getNavigation"),
                "()" + ref("PathNavigation"));
        require(nav.size() == 15 && self(nav.get(0)) && nav.get(1) instanceof MethodInsnNode call
                        && call.getOpcode() == INVOKEVIRTUAL && call.desc.equals(vehicle)
                        && nav.get(4).getOpcode() == INSTANCEOF && jumpsTo(nav.get(5), IFEQ, nav.get(12))
                        && self(nav.get(12)) && nav.get(13) instanceof FieldInsnNode field && field.getOpcode() == GETFIELD
                        && field.desc.equals(ref("PathNavigation")) && nav.get(14).getOpcode() == ARETURN,
                "unexpected passenger navigation " + target);
        String controlled = ((MethodInsnNode)nav.get(1)).name;
        var control = body(entity, controlled, vehicle);
        require(control.size() == 13 && self(control.get(0)) && vehicleRead(control.get(1))
                        && jumpsTo(control.get(2), IFNULL, control.get(11)) && self(control.get(3)) && vehicleRead(control.get(4))
                        && control.get(5) instanceof MethodInsnNode call && call.getOpcode() == INVOKEVIRTUAL
                        && call.owner.equals(entity) && call.desc.equals("()" + ref("LivingEntity"))
                        && self(control.get(6)) && jumpsTo(control.get(7), IF_ACMPNE, control.get(11))
                        && self(control.get(8)) && vehicleRead(control.get(9)) && jumpsTo(control.get(10), GOTO, control.get(12))
                        && control.get(11).getOpcode() == ACONST_NULL && control.get(12).getOpcode() == ARETURN,
                "unexpected controlled vehicle " + target);
        var passenger = (MethodInsnNode)control.get(5);
        require((read(cart).access & ACC_ABSTRACT) == 0, "abstract minecart " + cart);
        requireInheritedMember(cart, entity, passenger.name, passenger.desc);
        var result = body(entity, passenger.name, passenger.desc);
        require(result.size() == 2 && result.get(0).getOpcode() == ACONST_NULL && result.get(1).getOpcode() == ARETURN,
                "ordinary minecart can have a controller " + target);
        return controlled;
    }
    private void checkNavigationWrites(String owner, Set<String> checked) {
        String base = symbols.getProperty("PathNavigation");
        String path = symbols.getProperty("PathNavigation.path", "path");
        String delay = symbols.getProperty("PathNavigation.hasDelayedRecomputation", "hasDelayedRecomputation");
        for (String c = owner; !base.equals(c) && checked.add(c); c = read(c).superName) {
            for (var method : read(c).methods) for (var i : method.instructions) {
                if (!(i instanceof FieldInsnNode field) || field.getOpcode() != PUTFIELD) continue;
                if (!(field.name.equals(path) && field.desc.equals(ref("Path"))
                        || field.name.equals(delay) && field.desc.equals("Z"))) continue;
                for (String type = field.owner; game(type); type = read(type).superName)
                    require(!type.equals(base), "unwatched navigation write in " + c + "." + method.name);
            }
        }
    }
    private int verifyNavigations(ZipFile mod, String target) throws IOException {
        var owners = new LinkedHashSet<String>();
        var resource = mod.getEntry("fpu-navigations.txt");
        if (resource != null) {
            String version = target.split("-", 2)[1];
            String suffix = target.startsWith("fabric-1.") ? "-fabric" : "";
            var expected = Files.readAllLines(Path.of("versions", version + suffix + "-navigations.txt"));
            try (var in = mod.getInputStream(resource)) {
                var names = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).lines().toList();
                require(names.equals(expected), "incorrect navigation list for " + target);
                for (var name : names) {
                    String owner = name.replace('.', '/');
                    require(game(owner) && !name.contains("/") && owners.add(owner), "invalid navigation " + name);
                    require((read(owner).access & ACC_ABSTRACT) == 0, "abstract navigation " + owner);
                }
            }
        } else {
            // Older releases had four class literals and no navigation resource.
            require(!refined, "missing fpu-navigations.txt for " + target);
        }
        for (var kind : List.of("Ground", "Flying", "WaterBound", "Amphibious")) {
            var owner = symbols.getProperty(kind + "PathNavigation");
            if (resource == null) owners.add(owner);
            else require(owners.contains(owner), "missing navigation " + owner);
        }
        var checked = new HashSet<String>();
        for (var owner : owners) {
            requireInherited(owner, "PathNavigation", "shouldRecomputePath", "(L" + symbols.getProperty("BlockPos") + ";)Z");
            requireInherited(owner, "PathNavigation", "getPath", "()L" + symbols.getProperty("Path") + ";");
            if (resource != null) {
                requireInherited(owner, "PathNavigation", "recomputePath", "()V");
                checkNavigationWrites(owner, checked);
            }
        }
        return owners.size();
    }
    private String verify(String target, Path file) throws Exception {
        var mod = jars.getFirst();
        try (var in = mod.getInputStream(mod.getEntry("fpu-symbols.properties"))) { symbols.load(in); }
        require(target.equals(symbols.getProperty("target")), "target " + target);
        ported = symbols.containsKey("Brain.register");
        refined = symbols.containsKey("CubeVoxelShape");
        oldMemory = ported && target.contains("-1.");
        for (var key : symbols.stringPropertyNames()) if (game(symbols.getProperty(key))) map(symbols.getProperty(key));
        String controlled = verifyPassiveVehicle(mod, target);
        int mobs = 0;
        try (var in = new BufferedReader(new InputStreamReader(mod.getInputStream(mod.getEntry("fpu-mobs.txt"))))) {
            for (String name; (name = in.readLine()) != null;) {
                String owner = name.replace('.', '/');
                requireInherited(owner, "Mob", "getNavigation", "()L" + symbols.getProperty("PathNavigation") + ";");
                requireInherited(owner, "Entity", "isPassenger", "()Z");
                if (controlled != null) {
                    requireInherited(owner, "Entity", "getVehicle", "()" + ref("Entity"));
                    requireInheritedMember(owner, symbols.getProperty("Entity"), controlled, "()" + ref("Entity"));
                }
                mobs++;
            }
        }
        int navigations = verifyNavigations(mod, target);
        for (var e : mod.stream().filter(e -> e.getName().endsWith(".class")).toList()) {
            var c = read(e.getName().replaceFirst("\\.class$", ""));
            checkReferences(c);
            checkMixin(c);
        }
        boolean hot = ported || mod.getEntry("dev/fpu/hot/BehaviorOrder.class") != null;
        require(mobs > 0 && shadows == (oldMemory ? 4 : hot ? 5 : 2) + (refined ? 1 : 0) && heads == 1 && returns > 0, "mob/shadow/inject count " + mobs + "/" + shadows + "/" + heads + "/" + returns);
        var required = new HashSet<>(HOT.keySet());
        if (!oldMemory) required.remove("LegacyMemoryMixin");
        if (!refined) required.removeAll(Set.of("VoxelShapeMixin","RequirementsMixin"));
        require(mixins.size() == (hot ? 6 + required.size() : legacy ? 4 : 6) && (!hot || mixins.containsAll(required)), "unexpected mixins " + mixins);
        require(!hot || (overwrites == (oldMemory?2:3) && registrations==2 && memoryHooks==(oldMemory?4:0)),
                "Brain method count " + overwrites + "/" + registrations + "/" + memoryHooks);
        try (var in = mod.getInputStream(mod.getEntry("fastpathfindingupdates.mixins.json"))) {
            String config = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            for (var name : mixins) if (!HOT.containsKey(name)) require(config.contains("\"" + name + "\""), "missing mixin config " + name);
        }
        dryRun(file);
        var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        return String.join(",", target, digest, Path.of(jars.get(1).getName()).getFileName().toString(),
                ""+types.size(), ""+fields.size(), ""+methods.size(), ""+mobs, ""+shadows, tick, ""+heads, ""+returns, ""+hooks, ""+negatives,
                legacy ? ",,,," : String.join(",", ""+fastHooks, ""+entityWrites, ""+callbackWrites, ""+navigationWrites, ""+pathWrites),
                ""+navigations);
    }
    private static List<Path> servers(String target) throws IOException {
        var mc = target.split("-", 2)[1];
        var dir = Path.of(".servers", target);
        if (target.startsWith("fabric-")) {
            if (!mc.startsWith("1.")) return List.of(dir.resolve("versions/" + mc + "/server-" + mc + ".jar"));
            String relative = ".fabric/remappedJars/minecraft-" + mc + "-0.20.1/server-intermediary.jar";
            var direct = dir.resolve(relative);
            if (Files.exists(direct)) return List.of(direct);
            // A smoke-test or benchmark copy may have populated the mapped cache first.
            try (var copies = Files.find(Path.of(".servers"), 2, (p, a) -> a.isDirectory())) {
                return List.of(copies.map(p -> p.resolve(relative)).filter(Files::isRegularFile).sorted().findFirst()
                        .orElseThrow(() -> new FileNotFoundException(direct.toString())));
            }
        }
        var lib = dir.resolve("libraries/net");
        if (!mc.startsWith("1.")) return List.of(one(lib.resolve("neoforged/minecraft-server-patched"), ".jar"));
        var forge = target.startsWith("forge-");
        return List.of(one(lib.resolve(forge ? "minecraftforge/forge" : "neoforged/neoforge"), "-server.jar"),
                one(lib.resolve("minecraft/server"), "-srg.jar"));
    }
    private static Path one(Path dir, String suffix) throws IOException {
        try (var files = Files.walk(dir)) {
            var found = files.filter(p -> p.toString().endsWith(suffix)).toList();
            require(found.size() == 1, dir + " expected one " + suffix + ", got " + found);
            return found.getFirst();
        }
    }
    public static void main(String[] args) throws Exception {
        String version = args.length > 1 ? args[1] : "0.6.0";
        var rows = new ArrayList<String>();
        rows.add("target,sha256,server,gameTypes,gameFields,gameMethods,mobs,shadows,tick,head,returns,queryHooks,brokenAnchorsRejected,"
                + "fastQueryHooks,entityWrites,callbackWrites,navigationWrites,pathWrites,navigations");
        for (var mc : List.of("1.20.1","1.21.1","26.1.2","26.4.1","26.4")) {
            for (var loader : List.of(mc.equals("1.20.1") ? "forge" : "neoforge", "fabric")) {
                String target = loader + "-" + mc;
                System.out.println("Checking " + target);
                var mod = Path.of("build/libs/fastpathfindingupdates-" + target + "-" + version + ".jar");
                var jars = new ArrayList<ZipFile>();
                try {
                    jars.add(new ZipFile(mod.toFile()));
                    for (var server : servers(target)) jars.add(new ZipFile(server.toFile()));
                    rows.add(new Audit(jars, version.equals("0.1.0")).verify(target, mod));
                    System.out.println(rows.getLast());
                } finally { for (var zip : jars) zip.close(); }
            }
        }
        var output = Path.of(args.length == 0 ? ".cache/loaders/links.csv" : args[0]);
        Files.createDirectories(output.toAbsolutePath().getParent());
        Files.write(output, rows);
    }
}
