package dev.fpu.bootstrap;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import static org.junit.Assert.*;
import static org.objectweb.asm.Opcodes.*;

public final class ShapeHooksVerificationTest {
    private static ClassNode original() throws Exception {
        var node = new ClassNode();
        try (var in = ShapeHooksVerificationTest.class.getResourceAsStream(
                "/net/minecraft/server/level/ServerLevel.class")) {
            new ClassReader(in).accept(node,0);
        }
        return node;
    }

    private static MethodNode updates(ClassNode node) {
        return node.methods.stream().filter(m -> m.name.equals("sendBlockUpdated")).findFirst().orElseThrow();
    }

    private static List<MethodInsnNode> calls(MethodNode method) {
        List<MethodInsnNode> calls = new ArrayList<>();
        for (var i : method.instructions) if (i instanceof MethodInsnNode m) calls.add(m);
        return calls;
    }

    @Test public void preservesBothShapeLookupsAndNavigationSequence() throws Exception {
        var node = original();
        var method = updates(node);
        var instructions = method.instructions.toArray();
        var before = calls(method);
        assertEquals(2,before.stream().filter(m->m.name.equals("getCollisionShape")).count());
        var join = before.stream().filter(m->m.name.equals("joinIsNotEmpty")).findFirst().orElseThrow();
        String desc = join.desc;
        var expected = before.stream().map(m->m==join?"test":m.name).toList();
        assertEquals(1,ShapeHooks.install(node,new Properties()));
        assertArrayEquals(instructions,method.instructions.toArray());
        assertEquals(expected,calls(method).stream().map(m->m.name).toList());
        assertEquals("dev/fpu/hot/ShapeDifference",join.owner);
        assertEquals(desc,join.desc);
        assertEquals(INVOKESTATIC,join.getOpcode());
        assertThrows(IllegalStateException.class,()->ShapeHooks.install(node,new Properties()));
    }

    @Test public void supportsMappedClassesAndOverloadNames() throws Exception {
        var original = original();
        var level = updates(original);
        var join = calls(level).stream().filter(m->m.name.equals("joinIsNotEmpty")).findFirst().orElseThrow();
        String op = "net/minecraft/world/phys/shapes/BooleanOp";
        var mapped = new ClassNode();
        var names = new Properties();
        Map<String,String> map = Map.of(
                original.name,"test/level",
                original.name+".sendBlockUpdated"+level.desc,"update",
                join.owner,"test/shapes",
                join.owner+".joinIsNotEmpty"+join.desc,"difference",
                "net/minecraft/world/phys/shapes/VoxelShape","test/grid",
                op,"test/op",op+".NOT_SAME","xor");
        original.accept(new ClassRemapper(mapped,new SimpleRemapper(ASM9,map)));
        names.setProperty("ServerLevel","test/level");
        names.setProperty("ServerLevel.sendBlockUpdated","update");
        names.setProperty("Shapes","test/shapes");
        names.setProperty("Shapes.joinIsNotEmpty","difference");
        names.setProperty("VoxelShape","test/grid");
        names.setProperty("BooleanOp","test/op");
        names.setProperty("BooleanOp.NOT_SAME","xor");
        assertEquals(1,ShapeHooks.install(mapped,names));
        var method = mapped.methods.stream().filter(m -> m.name.equals("update")).findFirst().orElseThrow();
        assertTrue(calls(method).stream().anyMatch(m->m.name.equals("test")
                && m.owner.equals("dev/fpu/hot/ShapeDifference")
                && m.desc.equals("(Ltest/grid;Ltest/grid;Ltest/op;)Z")));
    }

    @Test public void supportsSharedFinalReturnInLoaderPatches() throws Exception {
        var node = original();
        var method = updates(node);
        var insns = method.instructions;
        var join = calls(method).stream().filter(m->m.name.equals("joinIsNotEmpty")).findFirst().orElseThrow();
        var branch = (JumpInsnNode)join.getNext();
        var immediate = branch.getNext();
        while (immediate.getOpcode() < 0) immediate = immediate.getNext();
        assertEquals(RETURN,immediate.getOpcode());
        insns.remove(immediate);
        var tail = insns.getLast();
        while (tail.getOpcode() < 0) tail = tail.getPrevious();
        assertEquals(RETURN,tail.getOpcode());
        var exit = new LabelNode();
        insns.insertBefore(tail,exit);
        branch.setOpcode(IFEQ);
        branch.label = exit;
        var snapshot = insns.toArray();
        assertEquals(1,ShapeHooks.install(node,new Properties()));
        assertArrayEquals(snapshot,insns.toArray());
        assertSame(exit,branch.label);
        assertEquals(IFEQ,branch.getOpcode());
        assertEquals("dev/fpu/hot/ShapeDifference",join.owner);
    }

    @Test public void failsBeforeEditingAnUnexpectedComparison() throws Exception {
        for (String fault : List.of("absent","double","operator","branch","descriptor")) {
            var node = original();
            var method = updates(node);
            var join = calls(method).stream().filter(m->m.name.equals("joinIsNotEmpty")).findFirst().orElseThrow();
            switch (fault) {
                case "absent" -> method.instructions.remove(join);
                case "double" -> method.instructions.insert(join,new MethodInsnNode(
                        INVOKESTATIC,join.owner,join.name,join.desc,false));
                case "operator" -> ((FieldInsnNode)join.getPrevious()).name = "AND";
                case "branch" -> ((JumpInsnNode)join.getNext()).setOpcode(IFEQ);
                case "descriptor" -> join.desc = "()Z";
            }
            assertThrows(fault,IllegalStateException.class,()->ShapeHooks.install(node,new Properties()));
            assertEquals("joinIsNotEmpty",join.name);
        }
    }
}
