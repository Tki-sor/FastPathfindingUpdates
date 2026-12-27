package dev.fpu.bootstrap;

import java.util.*;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/** Keep all five vanilla lambdas on the stack and feed them to a single ordered scan. */
final class CompetitorHooks {
    private static final String STREAM = "java/util/stream/Stream";
    private static final String P = "Ljava/util/function/Predicate;";
    private static final String F = "Ljava/util/function/Function;";
    private static final String R = "Ljava/lang/Object;Ljava/util/function/BinaryOperator;)Ljava/lang/Object;";
    private static final String FILTER = STREAM + ".filter(" + P + ")L" + STREAM + ";";
    private static final List<String> EXPECTED = List.of("java/util/List.stream()L" + STREAM + ";", FILTER,
            STREAM + ".map(" + F + ")L" + STREAM + ";", FILTER, FILTER, STREAM + ".reduce(" + R);

    static int install(ClassNode node) {
        return install(node, new Properties());
    }

    // Lambda names change across SRG, intermediary and official mappings.
    // Identify the one static callback that actually performs the list scan.
    private static boolean scan(MethodNode method) {
        if ((method.access & ACC_STATIC) == 0 || !method.desc.endsWith(")V")) return false;
        for (var i : method.instructions) {
            if (i instanceof MethodInsnNode m && m.getOpcode() == INVOKEINTERFACE
                    && m.owner.equals("java/util/List") && m.name.equals("stream")) return true;
        }
        return false;
    }

    static int install(ClassNode node, Properties symbols) {
        var matches = node.methods.stream().filter(CompetitorHooks::scan).toList();
        String owner = symbols.getProperty("PoiCompetitorScan", "net/minecraft/world/entity/ai/behavior/PoiCompetitorScan");
        if (!node.name.equals(owner) || matches.size() != 1)
            throw new IllegalStateException("FPU unexpected competitor scan target");
        var method = matches.get(0);
        var args = Type.getArgumentTypes(method.desc);
        if (args.length != 5 || Arrays.stream(args).anyMatch(t -> t.getSort() != Type.OBJECT))
            throw new IllegalStateException("FPU unexpected competitor callback arguments");
        var calls = new ArrayList<MethodInsnNode>();
        var lambdas = new ArrayList<String>();
        var loads = new ArrayList<Integer>();
        boolean scanning = false;
        for (var i : method.instructions) {
            if (i.getOpcode() == INVOKEINTERFACE) {
                scanning = true;
                calls.add((MethodInsnNode)i);
            } else if (scanning && i instanceof InvokeDynamicInsnNode lambda) {
                lambdas.add(lambda.name + lambda.desc);
            } else if (scanning && i instanceof VarInsnNode v && v.getOpcode() == ALOAD) {
                loads.add(v.var);
            } else if (scanning && (i instanceof FrameNode || (i.getOpcode() >= 0
                    && i.getOpcode() != POP && i.getOpcode() != RETURN))) {
                throw new IllegalStateException("FPU unexpected operation in competitor scan");
            }
        }
        if (!calls.stream().map(c -> c.owner + "." + c.name + c.desc).toList().equals(EXPECTED)
                || !loads.equals(List.of(2,3,4,2))
                || !lambdas.equals(List.of("test(" + args[2] + ")" + P, "apply()" + F, "test()" + P,
                        "test(" + args[3] + args[4] + ")" + P, "apply()Ljava/util/function/BinaryOperator;")))
            throw new IllegalStateException("FPU competitor stream signature changed");
        for (int i = 0; i < calls.size()-1; i++) method.instructions.remove(calls.get(i));
        method.instructions.set(calls.get(calls.size()-1), new MethodInsnNode(INVOKESTATIC,
                "dev/fpu/hot/CompetitorLoop", "scan", "(Ljava/util/List;" + P + F + P + P + R, false));
        method.maxStack = Math.max(method.maxStack, 7);
        return calls.size();
    }
    private CompetitorHooks() {}
}
