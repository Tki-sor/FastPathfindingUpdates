package dev.fpu;

import java.lang.invoke.MethodHandles;
import java.util.*;
import org.junit.Test;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.ClassNode;

import static org.junit.Assert.*;
import static org.objectweb.asm.Opcodes.*;
import static org.objectweb.asm.Type.getInternalName;

/** Run the actual vanilla and mixin loops against the same inputs without booting Minecraft. */
public final class BrainVerificationTest {
    enum Status { RUNNING, STOPPED }
    enum Memory { JOB_SITE, OTHER }
    static final class Slot { int value; }
    static final class Level {
        long time = 1L << 40;
        public long getGameTime() { return time++; }
    }
    interface Control {
        Status getStatus();
        boolean tryStart(Level level, Subject owner, long time);
    }
    static abstract class Subject {
        final Level level = new Level();
        final List<String> trace = new ArrayList<>();
        final Map<Integer, Map<String, Set<Control>>> availableBehaviorsByPriority = new TreeMap<>();
        final Map<Memory, Slot> memories = new HashMap<>();
        final Set<String> activeActivities = new HashSet<>() {
            @Override public boolean contains(Object key) {
                trace.add("group " + key);
                return super.contains(key);
            }
        };
        abstract List<Control> getRunningBehaviors();
        abstract void startEachNonRunningBehavior(Level level, Subject owner);
        abstract Slot getMemorySlotIfPresent(Memory type);
        void fpu$register(Object callback) {}
        void fpu$clear(Object callback) {}

        void add(int priority, String activity, Control... controls) {
            fpu$register(null);
            var groups = availableBehaviorsByPriority.computeIfAbsent(priority, p -> new HashMap<>());
            Collections.addAll(groups.computeIfAbsent(activity, a -> new LinkedHashSet<>()), controls);
        }
        void clear() {
            fpu$clear(null);
            availableBehaviorsByPriority.clear();
        }
    }
    static final class Task implements Control {
        final Subject brain;
        final String name;
        Status status = Status.STOPPED;
        Runnable start = () -> status = Status.RUNNING;
        Task(Subject brain, String name) { this.brain = brain; this.name = name; }
        @Override public Status getStatus() {
            brain.trace.add("read " + name + " " + status);
            return status;
        }
        @Override public boolean tryStart(Level level, Subject owner, long time) {
            assertSame(brain, owner);
            assertSame(brain.level, level);
            brain.trace.add("start " + name + " " + time);
            start.run();
            return status == Status.RUNNING;
        }
    }

    // Only replace the types at the Minecraft boundary. The bytecode, iteration logic,
    // fastutil list and production BehaviorOrder stay intact on both test paths.
    private static Subject subject(boolean mixin) throws Exception {
        String ai = "net/minecraft/world/entity/ai/";
        String source = mixin ? "dev/fpu/mixin/BrainMixin" : ai + "Brain";
        var node = new ClassNode();
        try (var in = BrainVerificationTest.class.getResourceAsStream("/" + source + ".class")) {
            new ClassReader(in).accept(node, ClassReader.SKIP_DEBUG);
        }
        var writer = new ClassWriter(0);
        var target = new ClassRemapper(writer, new SimpleRemapper(ASM9, Map.of(
                source, "dev/fpu/TestBrain",
                "net/minecraft/server/level/ServerLevel", getInternalName(Level.class),
                "net/minecraft/world/entity/LivingEntity", getInternalName(Subject.class),
                "net/minecraft/world/entity/schedule/Activity", getInternalName(String.class),
                ai + "behavior/BehaviorControl", getInternalName(Control.class),
                ai + "behavior/Behavior$Status", getInternalName(Status.class),
                ai + "memory/MemoryModuleType", getInternalName(Memory.class),
                ai + "memory/MemorySlot", getInternalName(Slot.class),
                "org/spongepowered/asm/mixin/injection/callback/CallbackInfo", "java/lang/Object")));
        String parent = getInternalName(Subject.class);
        target.visit(V17, ACC_FINAL | ACC_SUPER, source, null, parent, null);
        var ctor = target.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitMethodInsn(INVOKESPECIAL, parent, "<init>", "()V", false);
        ctor.visitInsn(RETURN);
        ctor.visitMaxs(1, 1);
        ctor.visitEnd();
        for (var field : node.fields) if (field.name.startsWith("fpu$")) field.accept(target);
        var loops = Set.of("getRunningBehaviors", "startEachNonRunningBehavior", "getMemorySlotIfPresent");
        for (var method : node.methods) {
            if (loops.contains(method.name) || method.name.startsWith("fpu$")) {
                method.access = ACC_PUBLIC;
                method.accept(target);
            }
        }
        target.visitEnd();
        var type = MethodHandles.lookup().defineHiddenClass(writer.toByteArray(), true).lookupClass();
        return type.asSubclass(Subject.class).getDeclaredConstructor().newInstance();
    }

    @Test public void readActivityOncePerGroupAndStatusBeforeEveryAttempt() throws Exception {
        assertEquals(changingActivities(subject(false)), changingActivities(subject(true)));
    }

    private static List<String> changingActivities(Subject b) {
        var change = new Task(b, "change");
        var awake = new Task(b, "awake");
        var blocked = new Task(b, "blocked");
        var retry = new Task(b, "retry");
        var skipped = new Task(b, "skipped");
        awake.status = Status.RUNNING;
        change.start = () -> {
            b.activeActivities.remove("day");
            b.activeActivities.add("night");
            awake.status = Status.STOPPED;
            blocked.status = Status.RUNNING;
            change.status = Status.RUNNING;
        };
        retry.start = () -> retry.start = () -> retry.status = Status.RUNNING;
        b.activeActivities.add("day");
        b.add(12, "night", retry, change);
        b.add(10, "day", skipped);
        b.add(9, "night", retry);
        b.add(0, "night");
        b.add(-5, "day", change, awake, blocked);
        b.startEachNonRunningBehavior(b.level, b);
        assertEquals((1L << 40) + 1, b.level.time);
        assertEquals(List.of(change, awake, blocked, retry, retry, change), b.getRunningBehaviors());
        b.startEachNonRunningBehavior(b.level, b);
        return b.trace;
    }

    @Test public void registrationAndClearInvalidateWithoutChangingExistingSnapshots() throws Exception {
        assertEquals(rebuild(subject(false)), rebuild(subject(true)));
    }

    private static List<String> rebuild(Subject b) {
        assertTrue(b.getRunningBehaviors().isEmpty());
        var a = new Task(b, "a");
        var z = new Task(b, "z");
        a.status = z.status = Status.RUNNING;
        b.add(3, "inactive", z);
        var first = b.getRunningBehaviors();
        b.add(-3, "inactive", a, z);
        b.add(3, "inactive", z, a);
        var second = b.getRunningBehaviors();
        assertEquals(List.of(z), first);
        assertEquals(List.of(a, z, z, a), second);
        first.clear();
        assertEquals(second, b.getRunningBehaviors());
        a.status = Status.STOPPED;
        assertEquals(List.of(z, z), b.getRunningBehaviors());
        b.clear();
        assertTrue(b.getRunningBehaviors().isEmpty());
        b.add(5, "new", a);
        b.activeActivities.add("new");
        b.startEachNonRunningBehavior(b.level, b);
        assertEquals(List.of(a), b.getRunningBehaviors());
        assertEquals(List.of(a, z, z, a), second);
        return b.trace;
    }

    @Test public void mixedRegistrationsAndLiveStatusesMatchVanilla() throws Exception {
        var vanilla = subject(false);
        var optimized = subject(true);
        var random = new Random(847291);
        var tasks = new Task[2][24];
        for (int i = 0; i < tasks[0].length; i++) {
            tasks[0][i] = new Task(vanilla, "t" + i);
            tasks[1][i] = new Task(optimized, "t" + i);
        }
        for (int step = 0; step < 2000; step++) {
            int action = random.nextInt(32), priority = random.nextInt(7) - 3;
            int id = random.nextInt(tasks[0].length);
            String activity = "activity" + random.nextInt(8);
            for (int side = 0; side < 2; side++) {
                Subject b = side == 0 ? vanilla : optimized;
                b.trace.clear();
                if (action == 0) b.clear();
                else if (action < 13) b.add(priority, activity, tasks[side][id]);
                else if (action < 18) b.activeActivities.add(activity);
                else if (action < 23) b.activeActivities.remove(activity);
                else if (action < 28) tasks[side][id].status = Status.STOPPED;
                else b.startEachNonRunningBehavior(b.level, b);
                for (var running : b.getRunningBehaviors()) b.trace.add("running " + ((Task)running).name);
            }
            assertEquals("step " + step, vanilla.trace, optimized.trace);
        }
    }

    @Test public void missingJobSiteIsRecheckedAndSlotContentsStayLivePerBrain() throws Exception {
        var vanilla = subject(false);
        var optimized = subject(true);
        var neighbor = subject(true);
        var site = new Slot();
        var other = new Slot();
        for (var brain : List.of(vanilla, optimized)) {
            assertNull(brain.getMemorySlotIfPresent(Memory.JOB_SITE));
            brain.memories.putIfAbsent(Memory.JOB_SITE, site);
            brain.memories.putIfAbsent(Memory.OTHER, other);
            assertSame(site, brain.getMemorySlotIfPresent(Memory.JOB_SITE));
            assertSame(other, brain.getMemorySlotIfPresent(Memory.OTHER));
        }
        site.value = 42;
        assertEquals(42, optimized.getMemorySlotIfPresent(Memory.JOB_SITE).value);
        assertNull(neighbor.getMemorySlotIfPresent(Memory.JOB_SITE));
        neighbor.memories.putIfAbsent(Memory.JOB_SITE, other);
        assertSame(other, neighbor.getMemorySlotIfPresent(Memory.JOB_SITE));
        assertSame(site, optimized.getMemorySlotIfPresent(Memory.JOB_SITE));
    }
}
