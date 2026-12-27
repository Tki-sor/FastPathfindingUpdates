package dev.fpu.bootstrap;

import com.google.common.collect.ImmutableMap;
import dev.fpu.hot.MemoryRequirements;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.util.*;
import org.junit.Test;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.*;
import org.objectweb.asm.tree.*;
import static org.junit.Assert.*;
import static org.objectweb.asm.Opcodes.*;

public class RequirementsHooksVerificationTest {
    private static final String BEHAVIOR = "net/minecraft/world/entity/ai/behavior/Behavior";
    private static final String CHECK = "hasRequiredMemories";

    private static ClassNode read(String name, int flags) throws IOException {
        try (var in = RequirementsHooksVerificationTest.class.getResourceAsStream("/" + name + ".class")) {
            var node = new ClassNode();
            new ClassReader(in).accept(node, flags);
            return node;
        }
    }

    private static byte[] bytes(ClassNode node) {
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    @Test public void verifiesFramesAndRejectsDuplicateInstall() throws IOException {
        for (int flags : List.of(0, ClassReader.EXPAND_FRAMES)) {
            var node = read(BEHAVIOR, flags);
            assertEquals(1, RequirementsHooks.install(node, new Properties()));
            byte[] code = bytes(node);
            new ClassLoader(getClass().getClassLoader()) {
                void verify() { defineClass(null, code, 0, code.length).getDeclaredMethods(); }
            }.verify();
            assertThrows(IllegalStateException.class, () -> RequirementsHooks.install(node, new Properties()));
            assertArrayEquals(code, bytes(node));
        }
    }

    @Test public void rejectsChangedLoopBeforeAnyEdit() throws IOException {
        for (var fault : List.of("getter", "call", "cast", "slot", "branch", "extra", "field", "collision")) {
            var node = read(BEHAVIOR, 0);
            var method = node.methods.stream().filter(m -> m.name.equals(CHECK)).findFirst().orElseThrow();
            LabelNode success = null;
            for (var i : method.instructions) {
                if (fault.equals("getter") && i instanceof MethodInsnNode m && m.name.equals("getBrain")) m.name += "2";
                if (fault.equals("call") && i instanceof MethodInsnNode m && m.name.equals("checkMemory")) m.desc = "()Z";
                if (fault.equals("cast") && i instanceof TypeInsnNode t && t.desc.endsWith("/MemoryStatus")) t.desc = "java/lang/Object";
                if (fault.equals("slot") && i instanceof VarInsnNode v && v.var == 4 && v.getOpcode() == ALOAD) v.var++;
                if (i.getOpcode() == IFEQ) success = ((JumpInsnNode)i).label;
                if (fault.equals("branch") && i.getOpcode() == IFNE) ((JumpInsnNode)i).label = success;
            }
            if (fault.equals("extra")) method.instructions.insert(new InsnNode(NOP));
            if (fault.equals("field")) node.fields.stream().filter(f -> f.name.equals("entryCondition"))
                    .findFirst().orElseThrow().access &= ~ACC_FINAL;
            if (fault.equals("collision")) node.fields.add(new FieldNode(ACC_PRIVATE, "fpu$requirements", "I", null, null));
            var before = bytes(node);
            assertThrows(IllegalStateException.class, () -> RequirementsHooks.install(node, new Properties()));
            assertArrayEquals(before, bytes(node));
        }
    }

    @Test public void onlyReusesTheSameImmutableMap() {
        var first = ImmutableMap.of("k", "v");
        var cache = MemoryRequirements.prepare(null, first);
        assertNotNull(cache);
        assertSame(cache, MemoryRequirements.prepare(cache, first));
        var changed = MemoryRequirements.prepare(cache, ImmutableMap.of("k", "v"));
        assertNotNull(changed);
        assertNotSame(cache, changed);
        assertNull(MemoryRequirements.prepare(cache, null));
        assertNull(MemoryRequirements.prepare(cache, Map.of("k", "v")));
        assertNull(MemoryRequirements.prepare(cache, Collections.unmodifiableMap(new HashMap<>(first))));
    }

    // Load the actual game method into a minimal holder, substituting recording brain
    // and entity types. The original and transformed methods see the same inputs.
    public static class Holder {
        public final Map<?, ?> entryCondition;
        public Holder(Map<?, ?> map) { entryCondition = map; }
    }

    public record Key(int index) {}
    public enum Status { PRESENT, ABSENT }

    public static class Entity {
        final List<String> trace = new ArrayList<>();
        final Mind[] minds = {new Mind(this, 0), new Mind(this, 1)};
        int calls, mask;
        RuntimeException failure;

        public Mind getBrain() {
            trace.add("brain " + calls);
            return minds[calls++ & 1];
        }
    }

    public record Mind(Entity owner, int id) {
        public boolean checkMemory(Key key, Status status) {
            owner.trace.add(id + " " + key.index() + " " + status);
            if (owner.failure != null) throw owner.failure;
            return (owner.mask & (1 << key.index())) != 0;
        }
    }

    private static final class Harness extends ClassLoader {
        private final Class<?> holder;
        private final java.lang.reflect.Method check;

        Harness(boolean fast) throws Exception {
            super(RequirementsHooksVerificationTest.class.getClassLoader());
            var source = read(BEHAVIOR, ClassReader.SKIP_DEBUG);
            if (fast) RequirementsHooks.install(source, new Properties());
            var shell = read(Type.getInternalName(Holder.class), ClassReader.SKIP_DEBUG);
            for (var f : source.fields) if (f.name.startsWith("fpu$")) shell.fields.add(f);
            var method = source.methods.stream().filter(m -> m.name.equals(CHECK)).findFirst().orElseThrow();
            method.access = ACC_PUBLIC;
            method.signature = null;
            shell.methods.add(method);
            var mapping = new SimpleRemapper(ASM9, Map.of(
                    BEHAVIOR, shell.name,
                    "net/minecraft/world/entity/LivingEntity", Type.getInternalName(Entity.class),
                    "net/minecraft/world/entity/ai/Brain", Type.getInternalName(Mind.class),
                    "net/minecraft/world/entity/ai/memory/MemoryModuleType", Type.getInternalName(Key.class),
                    "net/minecraft/world/entity/ai/memory/MemoryStatus", Type.getInternalName(Status.class)));
            if (fast) load(read(Type.getInternalName(MemoryRequirements.class), 0), mapping);
            holder = load(shell, mapping);
            check = holder.getMethod(CHECK, Entity.class);
        }

        private Class<?> load(ClassNode source, Remapper mapping) {
            var writer = new ClassWriter(0);
            source.accept(new ClassRemapper(writer, mapping));
            byte[] bytes = writer.toByteArray();
            return defineClass(null, bytes, 0, bytes.length);
        }

        Object create(Map<?, ?> map) throws Exception {
            return holder.getConstructor(Map.class).newInstance(map);
        }

        boolean test(Object owner, Entity entity) throws Throwable {
            try { return (boolean)check.invoke(owner, entity); }
            catch (InvocationTargetException e) { throw e.getCause(); }
        }
    }

    @Test public void sameVisitsShortCircuitAndLiveBrainOnEveryCall() throws Throwable {
        var original = new Harness(false);
        var optimized = new Harness(true);
        var builder = ImmutableMap.<Key,Status>builder();
        for (int count = 0; count <= 7; count++) {
            if (count > 0) builder.put(new Key((count * 3) % 7), count % 2 == 0 ? Status.PRESENT : Status.ABSENT);
            var conditions = builder.build();
            var a = original.create(conditions);
            var b = optimized.create(conditions);
            var left = new Entity();
            var right = new Entity();
            for (int mask = 0; mask < 128; mask++) {
                left.mask = right.mask = mask;
                left.trace.clear();
                right.trace.clear();
                assertEquals(original.test(a, left), optimized.test(b, right));
                assertEquals(left.trace, right.trace);
            }
        }
    }

    @Test public void preservesMutableSourcesAndExceptions() throws Throwable {
        var optimized = new Harness(true);
        var map = new LinkedHashMap<Key,Status>();
        var owner = optimized.create(Collections.unmodifiableMap(map));
        var entity = new Entity();
        assertTrue(optimized.test(owner, entity));
        map.put(new Key(2), Status.ABSENT);
        assertFalse(optimized.test(owner, entity));
        map.clear();
        assertTrue(optimized.test(owner, entity));
        assertThrows(NullPointerException.class, () -> optimized.test(optimized.create(null), entity));

        var malformed = optimized.create(ImmutableMap.of(new Key(0), Status.PRESENT, "bad", "value"));
        assertFalse(optimized.test(malformed, entity));
        entity.mask = 1;
        assertThrows(ClassCastException.class, () -> optimized.test(malformed, entity));
        entity.failure = new IllegalStateException("probe");
        assertSame(entity.failure, assertThrows(IllegalStateException.class, () -> optimized.test(malformed, entity)));
    }
}
