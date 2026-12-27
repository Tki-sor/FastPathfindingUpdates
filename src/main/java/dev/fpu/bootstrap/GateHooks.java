package dev.fpu.bootstrap;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/** Validate the start, tick and stop scans together before modifying any of them. */
final class GateHooks {
    private static final String PKG = "net/minecraft/world/entity/ai/behavior/";
    private static final String STREAM = "java/util/stream/Stream";
    private static final String PREDICATE = "Ljava/util/function/Predicate;";
    private static final String CONSUMER = "Ljava/util/function/Consumer;";
    private static final String LOOPS = "dev/fpu/hot/GateLoops";

    private final String owner, list, args, behaviors, stream;
    private final String policy, runningPolicy, tryStart, apply;

    private GateHooks(Properties names) {
        owner = names.getProperty("GateBehavior", PKG + "GateBehavior");
        list = names.getProperty("ShufflingList", PKG + "ShufflingList");
        args = "(L" + names.getProperty("ServerLevel", "net/minecraft/server/level/ServerLevel")
                + ";L" + names.getProperty("LivingEntity", "net/minecraft/world/entity/LivingEntity") + ";J)";
        behaviors = names.getProperty("GateBehavior.behaviors", "behaviors");
        stream = names.getProperty("ShufflingList.stream", "stream");
        policy = names.getProperty("GateBehavior$RunningPolicy", PKG + "GateBehavior$RunningPolicy");
        runningPolicy = names.getProperty("GateBehavior.runningPolicy", "runningPolicy");
        tryStart = names.getProperty("BehaviorControl.tryStart", "tryStart");
        apply = names.getProperty("GateBehavior$RunningPolicy.apply", "apply");
    }

    private static void require(boolean ok, String detail) {
        if (!ok) throw new IllegalStateException("FPU unexpected GateBehavior bytecode: " + detail);
    }

    private static AbstractInsnNode next(AbstractInsnNode i) {
        do {
            i = i.getNext();
            require(i != null && !(i instanceof FrameNode), "interrupted stream");
        } while (i.getOpcode() < 0);
        return i;
    }

    private static boolean call(AbstractInsnNode i, String name, String desc) {
        return i instanceof MethodInsnNode m && m.getOpcode() == INVOKEINTERFACE
                && m.owner.equals(STREAM) && m.name.equals(name) && m.desc.equals(desc);
    }

    private static void load(AbstractInsnNode i, int opcode, int slot) {
        require(i instanceof VarInsnNode v && v.getOpcode() == opcode && v.var == slot, "local " + slot);
    }

    private boolean isStream(AbstractInsnNode i) {
        return i instanceof MethodInsnNode m && m.getOpcode() == INVOKEVIRTUAL && !m.itf
                && m.owner.equals(list) && m.name.equals(stream) && m.desc.equals("()L"+STREAM+";");
    }

    private Runnable start(ClassNode node) {
        var starts = node.methods.stream().filter(m -> (m.access & ACC_STATIC) == 0
                && m.name.equals(tryStart) && m.desc.equals(args+"Z")).toList();
        require(starts.size() == 1, "tryStart method");
        var insns = starts.get(0).instructions;
        FieldInsnNode receiver = null;
        int streams = 0, calls = 0;
        for (var i : insns) {
            if (i instanceof FieldInsnNode f && f.owner.equals(owner) && f.name.equals(runningPolicy)) {
                require(receiver == null && f.getOpcode() == GETFIELD && f.desc.equals("L"+policy+";"),
                        "running policy field");
                receiver = f;
            }
            if (isStream(i)) streams++;
            if (i instanceof MethodInsnNode m && m.owner.equals(policy) && m.name.equals(apply)) calls++;
        }
        require(receiver != null && streams == 1 && calls == 1, "tryStart scan count");
        var self = next(receiver);
        load(self, ALOAD, 0);
        var field = next(self);
        require(field instanceof FieldInsnNode f && f.getOpcode() == GETFIELD && f.owner.equals(owner)
                && f.name.equals(behaviors) && f.desc.equals("L"+list+";"), "tryStart behaviors");
        var source = next(field);
        require(isStream(source), "tryStart stream");
        var level = next(source);
        var entity = next(level);
        var time = next(entity);
        load(level, ALOAD, 1);
        load(entity, ALOAD, 2);
        load(time, LLOAD, 3);
        var call = next(time);
        String tail = args.substring(1)+"V";
        require(call instanceof MethodInsnNode m && m.getOpcode() == INVOKEVIRTUAL && !m.itf
                && m.owner.equals(policy) && m.name.equals(apply)
                && m.desc.equals("(L"+STREAM+";"+tail), "running policy apply");
        // Leave entry checks, status, OrderPolicy.apply (including RNG), and return value untouched.
        return () -> {
            insns.remove(source);
            insns.set(call, new MethodInsnNode(INVOKESTATIC, LOOPS, "start",
                    "(L"+policy+";L"+list+";"+tail, false));
        };
    }

    private int scans(MethodNode method, List<Runnable> changes) {
        int found = 0;
        for (var i : method.instructions) {
            if (i instanceof FieldInsnNode f && f.owner.equals(owner) && f.name.equals(behaviors)) {
                require(f.getOpcode() == GETFIELD && f.desc.equals("L"+list+";"), method.name+" behaviors");
                var source = next(f);
                require(isStream(source), method.name+" stream");
                changes.add(patch((MethodInsnNode)source, method, found == 1));
                found++;
            }
        }
        return found;
    }

    private Runnable patch(MethodInsnNode source, MethodNode method, boolean none) {
        var test = next(source);
        require(test instanceof InvokeDynamicInsnNode d && d.name.equals("test") && d.desc.equals("()"+PREDICATE),
                "running predicate");
        var first = next(test);
        var insns = method.instructions;
        if (none) {
            require(call(first, "noneMatch", "("+PREDICATE+")Z") && next(first).getOpcode() == IFEQ, "noneMatch");
            return () -> {
                insns.remove(source);
                insns.set(first, new MethodInsnNode(INVOKESTATIC, LOOPS, "noneMatch",
                        "(Ljava/lang/Iterable;"+PREDICATE+")Z", false));
            };
        }
        require(call(first, "filter", "("+PREDICATE+")L"+STREAM+";"), "filter");
        var level = next(first);
        var owner = next(level);
        var time = next(owner);
        load(level, ALOAD, 1);
        load(owner, ALOAD, 2);
        load(time, LLOAD, 3);
        var action = next(time);
        require(action instanceof InvokeDynamicInsnNode d && d.name.equals("accept") && d.desc.equals(args+CONSUMER),
                "behavior action");
        var end = next(action);
        require(call(end, "forEach", "("+CONSUMER+")V"), "forEach");
        return () -> {
            insns.remove(source);
            insns.remove(first);
            insns.set(end, new MethodInsnNode(INVOKESTATIC, LOOPS, "forEach",
                    "(Ljava/lang/Iterable;"+PREDICATE+CONSUMER+")V", false));
            method.maxStack++; // Keep the predicate on the stack while capturing the action.
        };
    }

    static int install(ClassNode node) {
        return install(node, new Properties());
    }

    static int install(ClassNode node, Properties symbols) {
        var hooks = new GateHooks(symbols);
        require(node.name.equals(hooks.owner), node.name);
        // The two void callbacks have identical descriptors. The tick callback
        // visits behaviors twice, the stop callback only once. Their names
        // vary by loader and are inherited from BehaviorControl on Fabric.
        var methods = node.methods.stream()
                .filter(m -> (m.access & ACC_STATIC) == 0 && m.desc.equals(hooks.args + "V")).toList();
        require(methods.size() == 2, "callback pair");
        // Validate all three pipelines before removing anything. Keep both original
        // lambda factories, the stop branch, and the exit memory erases in place.
        var changes = new ArrayList<Runnable>();
        changes.add(hooks.start(node));
        int first = hooks.scans(methods.get(0), changes);
        int second = hooks.scans(methods.get(1), changes);
        require((first == 1 && second == 2) || (first == 2 && second == 1), "callback scans");
        changes.forEach(Runnable::run);
        return changes.size();
    }
}
