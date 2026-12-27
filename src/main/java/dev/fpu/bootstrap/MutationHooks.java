package dev.fpu.bootstrap;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/**
 * Validate the entire class before changing it. A no-argument static call after
 * the write leaves the operand stack intact, including a Set/List return value.
 * Invalidate immediately so calls later in the same method can safely re-enter.
 */
final class MutationHooks {
    private static final String CHANGES = "dev/fpu/Changes";
    private static final String ACCESS = "dev/fpu/WorldState$Access";
    private static final String UNTRACK = "fpu$onMobUntracked";
    private final Properties names;

    MutationHooks(Properties names) {
        this.names = names;
    }

    private String type(String key) {
        return Objects.requireNonNull(names.getProperty(key), key);
    }

    private String ref(String key) {
        return "L" + type(key) + ";";
    }

    private boolean field(AbstractInsnNode i, int op, String owner, String name, String desc) {
        return i instanceof FieldInsnNode f && f.getOpcode() == op && f.owner.equals(type(owner))
                && f.name.equals(names.getProperty(owner + "." + name, name)) && f.desc.equals(desc);
    }

    private static AbstractInsnNode next(AbstractInsnNode i) {
        if (i == null) return null;
        do { i = i.getNext(); } while (i != null && i.getOpcode() < 0);
        return i;
    }

    private static void require(boolean ok, String detail) {
        if (!ok) throw new IllegalStateException("FPU unexpected mutation bytecode: " + detail);
    }

    private static void count(String name, int actual, int expected) {
        require(actual == expected, name + " expected " + expected + " but found " + actual);
    }

    int install(ClassNode node) {
        var sites = new LinkedHashMap<AbstractInsnNode, InsnList>();
        Removal removal = null;
        for (var method : node.methods) {
            for (var i : method.instructions) {
                require(!(i instanceof MethodInsnNode m && (m.owner.equals(CHANGES) && m.name.startsWith("invalidate")
                        || m.owner.equals(ACCESS) && m.name.equals(UNTRACK))),
                        "duplicate installation on " + node.name);
            }
        }
        if (node.name.equals(type("Entity"))) entity(node, sites);
        else if (node.name.equals(type("ServerLevel$EntityCallbacks"))) removal = callbacks(node, sites);
        else if (node.name.equals(type("PathNavigation"))) navigation(node, sites);
        else if (node.name.equals(type("Path"))) path(node, sites);
        else throw new IllegalStateException("FPU unknown mutation target " + node.name);

        sites.forEach((site, list) -> {
            String hook = node.name.equals(type("PathNavigation")) ? "invalidateRoutes" :
                    node.name.equals(type("Path")) || field(site, PUTFIELD, "Entity", "position", ref("Vec3"))
                            ? "invalidateGeometry" : "invalidate";
            list.insert(site, new MethodInsnNode(INVOKESTATIC, CHANGES, hook, "()V", false));
        });
        if (removal != null) removal.install();
        return sites.size();
    }

    private void entity(ClassNode node, Map<AbstractInsnNode, InsnList> sites) {
        int positions = 0, mounts = 0, dismounts = 0;
        for (var method : node.methods) {
            if (method.name.equals("<init>")) continue;
            for (var i : method.instructions) {
                if (field(i, PUTFIELD, "Entity", "position", ref("Vec3"))) {
                    require(method.desc.equals("(DDD)V"), "Entity.position writer " + method.name);
                    positions++;
                } else if (field(i, PUTFIELD, "Entity", "vehicle", ref("Entity"))) {
                    if (method.desc.equals("()V")) dismounts++;
                    else {
                        require(method.desc.equals("(" + ref("Entity") + "Z)Z")
                                || method.desc.equals("(" + ref("Entity") + "ZZ)Z"), "Entity.vehicle writer " + method.name);
                        mounts++;
                    }
                } else continue;
                sites.put(i, method.instructions);
            }
        }
        count("Entity.position", positions, 1);
        count("Entity.vehicle mount", mounts, 1);
        count("Entity.vehicle dismount", dismounts, 1);
    }

    private record Removal(MethodNode method, AbstractInsnNode field, AbstractInsnNode call) {
        void install() {
            // Carry the actual level under Set.remove. The immediate static
            // invalidation preserves [level, result]. Leave the result intact.
            var code = method.instructions;
            code.insertBefore(field, new InsnNode(DUP));
            var cleanup = new InsnList();
            cleanup.add(new InsnNode(SWAP));
            cleanup.add(new MethodInsnNode(INVOKEINTERFACE, ACCESS, UNTRACK, "()V", true));
            code.insert(call.getNext(), cleanup);
            method.maxStack++;
        }
    }

    private Removal callbacks(ClassNode node, Map<AbstractInsnNode, InsnList> sites) {
        int adds = 0, removes = 0;
        Removal removal = null;
        for (var method : node.methods) for (var i : method.instructions) {
            if (!field(i, GETFIELD, "ServerLevel", "navigatingMobs", "Ljava/util/Set;")) continue;
            var argument = next(i);
            var call = next(argument);
            require(argument instanceof VarInsnNode && argument.getOpcode() == ALOAD
                    && call instanceof MethodInsnNode m && m.getOpcode() == INVOKEINTERFACE
                    && m.owner.equals("java/util/Set") && m.desc.equals("(Ljava/lang/Object;)Z"),
                    "navigatingMobs use in " + method.name);
            switch (((MethodInsnNode) call).name) {
                case "add" -> adds++;
                case "remove" -> {
                    // Never carry an extra stack slot across a branch target or frame.
                    require(i.getNext() == argument && argument.getNext() == call,
                            "navigatingMobs.remove control flow in " + method.name);
                    removal = new Removal(method, i, call);
                    removes++;
                }
                default -> throw new IllegalStateException("FPU unexpected navigatingMobs operation in " + method.name);
            }
            sites.put(call, method.instructions);
        }
        count("navigatingMobs.add", adds, 1);
        count("navigatingMobs.remove", removes, 1);
        return removal;
    }

    private void navigation(ClassNode node, Map<AbstractInsnNode, InsnList> sites) {
        int recomputes = 0, moves = 0, stops = 0;
        for (var method : node.methods) for (var i : method.instructions) {
            if (!field(i, PUTFIELD, "PathNavigation", "path", ref("Path"))) continue;
            if (method.desc.equals("(" + ref("Path") + "D)Z")) moves++;
            else {
                require(method.desc.equals("()V"), "PathNavigation.path writer " + method.name);
                if (method.name.equals(names.getProperty("PathNavigation.recomputePath", "recomputePath"))) recomputes++;
                else stops++;
            }
            sites.put(i, method.instructions);
        }
        count("PathNavigation.recomputePath", recomputes, 2);
        count("PathNavigation.moveTo", moves, 2);
        count("PathNavigation.stop", stops, 1);
    }

    private void path(ClassNode node, Map<AbstractInsnNode, InsnList> sites) {
        int indices = 0, advances = 0, setters = 0, sets = 0, clears = 0;
        for (var method : node.methods) {
            int nodes = 0;
            for (var i : method.instructions) {
                if (field(i, GETFIELD, "Path", "nodes", "Ljava/util/List;")) nodes++;
                if (field(i, PUTFIELD, "Path", "nextNodeIndex", "I")) {
                    indices++;
                    if (method.desc.equals("()V")) advances++;
                    if (method.desc.equals("(I)V")) setters++;
                } else if (i instanceof MethodInsnNode m && m.getOpcode() == INVOKEINTERFACE
                        && m.owner.equals("java/util/List") && m.name.equals("set")) {
                    require(nodes == 1 && method.desc.equals("(I" + ref("Node") + ")V")
                            && m.desc.equals("(ILjava/lang/Object;)Ljava/lang/Object;"), "Path.replaceNode");
                    sets++;
                } else if (i instanceof MethodInsnNode m && m.getOpcode() == INVOKEINTERFACE
                        && m.owner.equals("java/util/List") && m.name.equals("clear")) {
                    require(nodes == 3 && method.desc.equals("(I)V") && m.desc.equals("()V"), "Path.truncateNodes");
                    clears++;
                } else continue;
                sites.put(i, method.instructions);
            }
        }
        count("Path.nextNodeIndex", indices, type("target").endsWith("-1.20.1") ? 3 : 4);
        count("Path.advance", advances, 1);
        count("Path.setNextNodeIndex", setters, 1);
        count("Path.replaceNode", sets, 1);
        count("Path.truncateNodes", clears, 1);
    }
}
