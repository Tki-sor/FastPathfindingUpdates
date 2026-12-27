package dev.fpu.bootstrap;

import java.util.Arrays;
import java.util.Properties;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/** Add an immutable-map fast path to the original Behavior method. */
final class RequirementsHooks {
    private static final String AI = "net/minecraft/world/entity/ai/";
    private static final String MAP = "Ljava/util/Map;";
    private static final String HELPER = "dev/fpu/hot/MemoryRequirements";
    private static final String CACHE = "L" + HELPER + ";";
    private static final String FIELD = "fpu$requirements";

    private static void require(boolean ok, String detail) {
        if (!ok) throw new IllegalStateException("FPU unexpected Behavior memory check: " + detail);
    }

    private static void call(AbstractInsnNode i, String owner, String name, String desc) {
        require(i instanceof MethodInsnNode m && m.owner.equals(owner) && m.name.equals(name)
                && m.desc.equals(desc) && m.itf == (i.getOpcode() == INVOKEINTERFACE), name);
    }

    private static void branch(AbstractInsnNode i, AbstractInsnNode expected) {
        AbstractInsnNode target = ((JumpInsnNode)i).label;
        while (target != null && target.getOpcode() < 0) target = target.getNext();
        require(target == expected, "branch target");
    }

    // An additional callback, changed cast, different short circuit or reordered read
    // would be skipped by the optimized scan. Check the complete method before editing.
    private static void validate(MethodNode method, Properties names, String owner, String conditions, String entity) {
        var code = Arrays.stream(method.instructions.toArray()).filter(i -> i.getOpcode() >= 0).toList();
        require(method.tryCatchBlocks.isEmpty() && Arrays.equals(code.stream().mapToInt(AbstractInsnNode::getOpcode).toArray(),
                new int[]{ALOAD, GETFIELD, INVOKEINTERFACE, INVOKEINTERFACE, ASTORE,
                        ALOAD, INVOKEINTERFACE, IFEQ, ALOAD, INVOKEINTERFACE, CHECKCAST, ASTORE,
                        ALOAD, INVOKEINTERFACE, CHECKCAST, ASTORE, ALOAD, INVOKEINTERFACE, CHECKCAST, ASTORE,
                        ALOAD, INVOKEVIRTUAL, ALOAD, ALOAD, INVOKEVIRTUAL, IFNE, ICONST_0, IRETURN,
                        GOTO, ICONST_1, IRETURN}), "loop shape");
        require(Arrays.equals(code.stream().filter(i -> i instanceof VarInsnNode)
                .mapToInt(i -> ((VarInsnNode)i).var).toArray(), new int[]{0,2,2,2,3,3,4,3,5,1,4,5}), "locals");
        var field = (FieldInsnNode)code.get(1);
        require(field.owner.equals(owner) && field.name.equals(conditions) && field.desc.equals(MAP), "map read");
        call(code.get(2), "java/util/Map", "entrySet", "()Ljava/util/Set;");
        call(code.get(3), "java/util/Set", "iterator", "()Ljava/util/Iterator;");
        call(code.get(6), "java/util/Iterator", "hasNext", "()Z");
        call(code.get(9), "java/util/Iterator", "next", "()Ljava/lang/Object;");
        call(code.get(13), "java/util/Map$Entry", "getKey", "()Ljava/lang/Object;");
        call(code.get(17), "java/util/Map$Entry", "getValue", "()Ljava/lang/Object;");
        String brain = names.getProperty("Brain", AI + "Brain");
        String key = names.getProperty("MemoryModuleType", AI + "memory/MemoryModuleType");
        String status = names.getProperty("MemoryStatus", AI + "memory/MemoryStatus");
        require(((TypeInsnNode)code.get(10)).desc.equals("java/util/Map$Entry")
                && ((TypeInsnNode)code.get(14)).desc.equals(key)
                && ((TypeInsnNode)code.get(18)).desc.equals(status), "entry casts");
        call(code.get(21), entity, names.getProperty("LivingEntity.getBrain", "getBrain"), "()L" + brain + ";");
        call(code.get(24), brain, names.getProperty("Brain.checkMemory", "checkMemory"), "(L" + key + ";L" + status + ";)Z");
        branch(code.get(7), code.get(29));
        branch(code.get(25), code.get(28));
        branch(code.get(28), code.get(5));
    }

    private static FrameNode frame(boolean expanded, String owner, String entity) {
        Object[] stack = {HELPER};
        return expanded ? new FrameNode(F_NEW, 2, new Object[]{owner, entity}, 1, stack)
                        : new FrameNode(F_SAME1, 0, null, 1, stack);
    }

    static int install(ClassNode node, Properties names) {
        String owner = names.getProperty("Behavior", AI + "behavior/Behavior");
        String entity = names.getProperty("LivingEntity", "net/minecraft/world/entity/LivingEntity");
        String conditions = names.getProperty("Behavior.entryCondition", "entryCondition");
        String name = names.getProperty("Behavior.hasRequiredMemories", "hasRequiredMemories");
        String desc = "(L" + entity + ";)Z";
        require(node.name.equals(owner) && node.fields.stream().noneMatch(f -> f.name.equals(FIELD)), "target");
        require(node.fields.stream().filter(f -> f.name.equals(conditions) && f.desc.equals(MAP)
                && (f.access & (ACC_STATIC | ACC_FINAL)) == ACC_FINAL).count() == 1, "condition field");
        var matches = node.methods.stream().filter(m -> m.name.equals(name) && m.desc.equals(desc)
                && (m.access & ACC_STATIC) == 0).toList();
        require(matches.size() == 1, "target method");
        var method = matches.get(0);
        validate(method, names, owner, conditions, entity);

        boolean expanded = Arrays.stream(method.instructions.toArray()).anyMatch(i -> i instanceof FrameNode f && f.type == F_NEW);
        var check = new LabelNode();
        var original = new LabelNode();
        var guard = new InsnList();
        guard.add(new VarInsnNode(ALOAD, 0));
        guard.add(new FieldInsnNode(GETFIELD, owner, FIELD, CACHE));
        guard.add(new VarInsnNode(ALOAD, 0));
        guard.add(new FieldInsnNode(GETFIELD, owner, conditions, MAP));
        guard.add(new MethodInsnNode(INVOKESTATIC, HELPER, "prepare", "(" + CACHE + MAP + ")" + CACHE, false));
        guard.add(new InsnNode(DUP));
        guard.add(new JumpInsnNode(IFNULL, original));
        // Keep the selected snapshot on the stack. Only publish it on a miss.
        guard.add(new InsnNode(DUP));
        guard.add(new VarInsnNode(ALOAD, 0));
        guard.add(new FieldInsnNode(GETFIELD, owner, FIELD, CACHE));
        guard.add(new JumpInsnNode(IF_ACMPEQ, check));
        guard.add(new InsnNode(DUP));
        guard.add(new VarInsnNode(ALOAD, 0));
        guard.add(new InsnNode(SWAP));
        guard.add(new FieldInsnNode(PUTFIELD, owner, FIELD, CACHE));
        guard.add(check);
        guard.add(frame(expanded, owner, entity));
        guard.add(new VarInsnNode(ALOAD, 1));
        guard.add(new MethodInsnNode(INVOKEVIRTUAL, HELPER, "check", desc, false));
        guard.add(new InsnNode(IRETURN));
        guard.add(original);
        guard.add(frame(expanded, owner, entity));
        guard.add(new InsnNode(POP));
        node.fields.add(new FieldNode(ACC_PRIVATE | ACC_TRANSIENT | ACC_SYNTHETIC, FIELD, CACHE, null, null));
        method.instructions.insert(guard);
        method.maxStack = Math.max(3, method.maxStack);
        return 1;
    }

    private RequirementsHooks() {}
}
