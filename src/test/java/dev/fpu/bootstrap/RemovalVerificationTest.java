package dev.fpu.bootstrap;

import dev.fpu.WorldState;
import java.lang.reflect.InvocationTargetException;
import java.util.*;
import org.junit.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import static org.junit.Assert.*;
import static org.objectweb.asm.Opcodes.*;

public class RemovalVerificationTest {
    public static final class Level implements WorldState.Access {
        public Set<Object> mobs = new HashSet<>();
        int cleanups;
        @Override public WorldState fpu$state() { throw new AssertionError("unexpected state creation"); }
        @Override public void fpu$onMobUntracked() {
            assertTrue(mobs.isEmpty());
            cleanups++;
        }
    }

    private static final String LEVEL = Type.getInternalName(Level.class);
    private static final String CALLBACKS = "test/EntityCallbacks";

    private static MutationHooks hooks() {
        var names = new Properties();
        for (String name : List.of("Entity", "PathNavigation", "Path", "Vec3")) names.setProperty(name, name);
        names.setProperty("ServerLevel", LEVEL);
        names.setProperty("ServerLevel.navigatingMobs", "mobs");
        names.setProperty("ServerLevel$EntityCallbacks", CALLBACKS);
        return new MutationHooks(names);
    }

    private static ClassNode callbacks() {
        var node = new ClassNode();
        node.visit(V17, ACC_PUBLIC | ACC_SUPER, CALLBACKS, null, "java/lang/Object", null);
        for (var name : List.of("add", "remove")) {
            var method = node.visitMethod(ACC_PUBLIC | ACC_STATIC, name, "(L" + LEVEL + ";Ljava/lang/Object;)Z", null, null);
            method.visitVarInsn(ALOAD, 0);
            method.visitFieldInsn(GETFIELD, LEVEL, "mobs", "Ljava/util/Set;");
            method.visitVarInsn(ALOAD, 1);
            method.visitMethodInsn(INVOKEINTERFACE, "java/util/Set", name, "(Ljava/lang/Object;)Z", true);
            method.visitInsn(IRETURN);
            method.visitMaxs(2, 2);
            method.visitEnd();
        }
        return node;
    }

    @Test public void removeInvalidatesFirstPreservesResultAndReleasesOnlyActualOwner() throws Exception {
        var node = callbacks();
        assertEquals(2, hooks().install(node));
        var code = node.methods.get(1).instructions;
        var invalidate = (MethodInsnNode)code.get(5);
        assertEquals("remove", ((MethodInsnNode)code.get(4)).name);
        assertEquals(INVOKESTATIC, invalidate.getOpcode());
        assertEquals("dev/fpu/Changes", invalidate.owner);
        assertEquals("invalidate", invalidate.name);
        var writer = new ClassWriter(0); // Require the transform to supply a valid max stack.
        node.accept(writer);
        byte[] bytes = writer.toByteArray();
        Class<?> callbacks = new ClassLoader(getClass().getClassLoader()) {
            Class<?> load() { return defineClass(null, bytes, 0, bytes.length); }
        }.load();
        var add = callbacks.getMethod("add", Level.class, Object.class);
        var remove = callbacks.getMethod("remove", Level.class, Object.class);
        var a = new Level();
        var b = new Level();
        var member = new Object();
        assertEquals(true, add.invoke(null, a, member));
        assertEquals(true, add.invoke(null, b, member));
        assertEquals(0, a.cleanups);
        assertEquals(true, remove.invoke(null, a, member));
        assertEquals(1, a.cleanups);
        assertEquals(0, b.cleanups);
        assertTrue(b.mobs.contains(member));
        assertEquals(false, remove.invoke(null, a, member));
        a.mobs = Set.of(member);
        int cleanups = a.cleanups;
        var error = assertThrows(InvocationTargetException.class, () -> remove.invoke(null, a, member));
        assertTrue(error.getCause() instanceof UnsupportedOperationException);
        assertEquals(cleanups, a.cleanups);
    }

    @Test public void unexpectedControlFlowRejectsTheWholeClassBeforeAnyEdits() {
        var node = callbacks();
        var code = node.methods.get(1).instructions;
        code.insert(code.get(1), new LabelNode());
        var error = assertThrows(IllegalStateException.class, () -> hooks().install(node));
        assertTrue(error.getMessage().contains("remove control flow"));
        assertEquals(5, node.methods.get(0).instructions.size());
        assertEquals(6, code.size());
        assertEquals(2, node.methods.get(1).maxStack);
    }
}
