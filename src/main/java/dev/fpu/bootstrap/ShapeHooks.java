package dev.fpu.bootstrap;

import java.util.Properties;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import static org.objectweb.asm.Opcodes.*;

/** Specialize only the existing two-shape NOT_SAME test in sendBlockUpdated. */
final class ShapeHooks {
    private static void require(boolean ok, String why) {
        if (!ok) throw new IllegalStateException("FPU unexpected block shape comparison: " + why);
    }

    private static AbstractInsnNode code(AbstractInsnNode node, boolean forward) {
        do {
            require(node != null, "incomplete instructions");
            node = forward ? node.getNext() : node.getPrevious();
        } while (node != null && node.getOpcode() < 0);
        require(node != null, "missing instruction");
        return node;
    }

    private static int local(AbstractInsnNode node, int opcode) {
        require(node instanceof VarInsnNode && node.getOpcode() == opcode, "shape local");
        return ((VarInsnNode)node).var;
    }

    private static boolean skipsNavigation(AbstractInsnNode branch) {
        if (!(branch instanceof JumpInsnNode jump)) return false;
        var next = code(branch,true);
        var target = code(jump.label,true);
        // Fabric jumps over an immediate return when the shapes differ.
        if (branch.getOpcode() == IFNE) {
            return next.getOpcode() == RETURN && target == code(next,true) && target.getOpcode() == NEW;
        }
        // Forge and NeoForge share the final return with the navigation loop.
        if (branch.getOpcode() != IFEQ || next.getOpcode() != NEW || target.getOpcode() != RETURN) {
            return false;
        }
        var last = next;
        for (var i = next.getNext(); i != null; i = i.getNext()) if (i.getOpcode() >= 0) last = i;
        return last == target;
    }

    static int install(ClassNode node, Properties names) {
        String owner = names.getProperty("ServerLevel","net/minecraft/server/level/ServerLevel");
        String pos = "L"+names.getProperty("BlockPos","net/minecraft/core/BlockPos")+";";
        String state = "L"+names.getProperty("BlockState","net/minecraft/world/level/block/state/BlockState")+";";
        String shape = "L"+names.getProperty("VoxelShape","net/minecraft/world/phys/shapes/VoxelShape")+";";
        String shapes = names.getProperty("Shapes","net/minecraft/world/phys/shapes/Shapes");
        String op = names.getProperty("BooleanOp","net/minecraft/world/phys/shapes/BooleanOp");
        String join = names.getProperty("Shapes.joinIsNotEmpty","joinIsNotEmpty");
        String joinDesc = "("+shape+shape+"L"+op+";)Z";
        String target = names.getProperty("ServerLevel.sendBlockUpdated","sendBlockUpdated");
        String desc = "("+pos+state+state+"I)V";
        var methods = node.methods.stream().filter(m -> m.name.equals(target) && m.desc.equals(desc)).toList();
        require(node.name.equals(owner) && methods.size() == 1, "target "+node.name);
        MethodInsnNode call = null;
        for (var insn : methods.get(0).instructions) {
            if (insn instanceof MethodInsnNode m && m.owner.equals(shapes)
                    && m.name.equals(join) && m.desc.equals(joinDesc)) {
                require(call == null && m.getOpcode() == INVOKESTATIC && !m.itf, "wrong or repeated join");
                call = m;
            }
        }
        require(call != null, "missing join");
        var field = code(call,false);
        require(field instanceof FieldInsnNode f && f.getOpcode() == GETSTATIC && f.owner.equals(op)
                && f.name.equals(names.getProperty("BooleanOp.NOT_SAME","NOT_SAME"))
                && f.desc.equals("L"+op+";"), "operator");
        var right = code(field,false);
        var left = code(right,false);
        require(local(left, ALOAD) != local(right, ALOAD), "aliased locals");
        require(local(code(left,false), ASTORE) == local(right, ALOAD), "second shape");
        require(skipsNavigation(code(call,true)), "navigation branch");

        // The helper has the same descriptor. Leave both collision lookups,
        // their order, the original branch, and every later instruction intact.
        call.owner = "dev/fpu/hot/ShapeDifference";
        call.name = "test";
        return 1;
    }

    private ShapeHooks() {}
}
