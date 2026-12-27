package dev.fpu.bootstrap;

import dev.fpu.hot.GateLoops;
import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.Behavior.Status;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.GateBehavior.RunningPolicy;
import net.minecraft.world.entity.ai.behavior.ShufflingList;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.*;
import static org.junit.Assert.*;

public final class GateHooksVerificationTest {
    private static final class Starts {
        final List<String> trace = new ArrayList<>();
        int running, succeed;
        RuntimeException failure;

        BehaviorControl<LivingEntity> task(int id) {
            return new BehaviorControl<>() {
                @Override public Status getStatus() {
                    trace.add("read " + id);
                    return (running & (1 << id)) != 0 ? Status.RUNNING : Status.STOPPED;
                }
                @Override public boolean tryStart(ServerLevel level, LivingEntity owner, long time) {
                    trace.add("start " + id + " " + time);
                    if (failure != null) throw failure;
                    // Change other entries even on a failed start. Subsequent reads must see it.
                    running ^= 1 << ((id + 1) % 4);
                    if ((succeed & (1 << id)) == 0) return false;
                    running |= 1 << id;
                    return true;
                }
                @Override public Set<MemoryModuleType<?>> getRequiredMemories() { throw new AssertionError(); }
                @Override public void tickOrStop(ServerLevel level, LivingEntity owner, long time) { throw new AssertionError(); }
                @Override public void doStop(ServerLevel level, LivingEntity owner, long time) { throw new AssertionError(); }
                @Override public String debugString() { throw new AssertionError(); }
            };
        }

        List<String> run(ShufflingList<BehaviorControl<? super LivingEntity>> list, RunningPolicy policy,
                         int status, int success, boolean optimized) {
            trace.clear();
            running = status;
            succeed = success;
            long time = (1L << 40) + 3;
            if (optimized) GateLoops.start(policy, list, null, null, time);
            else policy.apply(list.stream(), null, null, time);
            trace.add("result " + running);
            return List.copyOf(trace);
        }
    }

    @Test public void startsMatchBothVanillaPoliciesWithDuplicatesAndLiveStatus() {
        var context = new Starts();
        var list = new ShufflingList<BehaviorControl<? super LivingEntity>>();
        var tasks = List.of(context.task(0), context.task(1), context.task(2), context.task(3));
        for (var policy : List.of(RunningPolicy.RUN_ONE, RunningPolicy.TRY_ALL))
            assertEquals(context.run(list, policy, 0, 0, false), context.run(list, policy, 0, 0, true));
        for (int i : List.of(0, 1, 2, 0, 3, 2)) list.add(tasks.get(i), i + 1);
        for (int round = 0; round < 10; round++) {
            for (var policy : List.of(RunningPolicy.RUN_ONE, RunningPolicy.TRY_ALL))
                for (int mask = 0; mask < 16; mask++) for (int success = 0; success < 16; success++)
                    assertEquals(context.run(list, policy, mask, success, false),
                                 context.run(list, policy, mask, success, true));
            list.shuffle();
        }
    }

    @Test public void startPreservesFailuresAndCustomStreamSource() {
        var context = new Starts();
        var list = new ShufflingList<BehaviorControl<? super LivingEntity>>();
        list.add(context.task(0), 1).add(context.task(1), 1);
        context.failure = new IllegalStateException();
        for (var policy : List.of(RunningPolicy.RUN_ONE, RunningPolicy.TRY_ALL)) {
            assertSame(context.failure, assertThrows(IllegalStateException.class,
                    () -> context.run(list, policy, 0, 0, true)));
            assertEquals(List.of("read 0", "start 0 " + ((1L << 40) + 3)), context.trace);
        }
        context.failure = null;
        var custom = new ShufflingList<BehaviorControl<? super LivingEntity>>() {
            @Override public Iterator<BehaviorControl<? super LivingEntity>> iterator() { throw new AssertionError(); }
        };
        custom.add(context.task(0), 1);
        assertEquals(context.run(custom, RunningPolicy.TRY_ALL, 0, 1, false),
                     context.run(custom, RunningPolicy.TRY_ALL, 0, 1, true));
    }

    // Both runs use the very same shuffled entries. Duplicated controls and
    // changes to earlier and later controls expose snapshots and merged scans.
    private static List<String> run(ShufflingList<Integer> list, int mask, boolean loops) {
        var trace = new ArrayList<String>();
        var active = BitSet.valueOf(new long[]{mask});
        Predicate<Integer> check = i -> {
            trace.add("check " + i);
            return active.get(i);
        };
        Consumer<Integer> tick = i -> {
            trace.add("tick " + i);
            active.flip((i + 1) % 4);
            active.clear(i);
        };
        Consumer<Integer> stop = i -> {
            trace.add("stop " + i);
            active.clear((i + 2) % 4);
        };
        if (loops) GateLoops.forEach(list, check, tick);
        else list.stream().filter(check).forEach(tick);
        trace.add("none " + (loops ? GateLoops.noneMatch(list, check) : list.stream().noneMatch(check)));
        if (loops) GateLoops.forEach(list, check, stop);
        else list.stream().filter(check).forEach(stop);
        trace.add(active.toString());
        return trace;
    }

    @Test public void shuffledOrderLiveStatusAndShortCircuitAgreeWithStreams() {
        var list = new ShufflingList<Integer>();
        assertEquals(run(list, 0, false), run(list, 0, true));
        for (int i : List.of(0, 1, 2, 0, 3, 2)) list.add(i, i + 1);
        for (int round = 0; round < 10; round++) {
            for (int mask = 0; mask < 16; mask++) assertEquals(run(list, mask, false), run(list, mask, true));
            list.shuffle();
        }
    }

    @Test public void exceptionsStopTraversalAndPropagateUnchanged() {
        var error = new IllegalStateException();
        var seen = new ArrayList<Integer>();
        assertSame(error, assertThrows(IllegalStateException.class, () ->
                GateLoops.forEach(List.of(1,2,3), seen::add, i -> { if (i == 2) throw error; })));
        assertEquals(List.of(1,2), seen);
    }

    // The loader audit checks each production class separately.
    private static ClassNode gate() throws IOException {
        var node = new ClassNode();
        try (var in = GateHooksVerificationTest.class.getResourceAsStream(
                "/net/minecraft/world/entity/ai/behavior/GateBehavior.class")) {
            new ClassReader(in).accept(node, 0);
        }
        return node;
    }

    private static byte[] bytes(ClassNode node) {
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    @Test public void patchKeepsAllLambdaFactoriesAndUnrelatedStreams() throws IOException {
        var node = gate();
        var lambdas = new ArrayList<InvokeDynamicInsnNode>();
        for (var method : node.methods) for (var i : method.instructions)
            if (i instanceof InvokeDynamicInsnNode d) lambdas.add(d);
        assertEquals(4, GateHooks.install(node));
        var calls = new ArrayList<String>();
        for (var method : node.methods) for (var i : method.instructions) {
            if (i instanceof InvokeDynamicInsnNode d) assertTrue(lambdas.remove(d));
            if (i instanceof MethodInsnNode m && (m.owner.equals("dev/fpu/hot/GateLoops") || m.name.equals("stream")))
                calls.add(method.name+"."+m.name);
        }
        assertTrue(lambdas.isEmpty());
        assertEquals(List.of("tryStart.start", "tickOrStop.forEach", "tickOrStop.noneMatch",
                "doStop.forEach", "debugString.stream"), calls);
        byte[] code = bytes(node);
        new ClassLoader(getClass().getClassLoader()) {
            void verify() { defineClass(null, code, 0, code.length).getDeclaredMethods(); }
        }.verify();
    }

    @Test public void lateMismatchLeavesAllMethodsUnmodified() throws IOException {
        var node = gate();
        for (var method : node.methods) if (method.name.equals("doStop")) {
            for (var i : method.instructions) if (i instanceof MethodInsnNode m
                    && m.owner.equals("java/util/stream/Stream") && m.name.equals("forEach")) m.name = "forEachOrdered";
        }
        var before = bytes(node);
        assertThrows(IllegalStateException.class, () -> GateHooks.install(node));
        assertArrayEquals(before, bytes(node));
    }

    @Test public void rejectsInvalidAndRepeatedStartCallsBeforeAnyEdit() throws IOException {
        for (var fault : List.of("descriptor", "duplicate", "arguments", "missing")) {
            var node = gate();
            var start = node.methods.stream().filter(m -> m.name.equals("tryStart")).findFirst().orElseThrow();
            var insns = start.instructions;
            for (var i : insns) if (i instanceof MethodInsnNode m && m.owner.endsWith("$RunningPolicy")) {
                switch (fault) {
                    case "descriptor" -> m.desc = m.desc.replace("J)V", "D)V");
                    case "duplicate" -> insns.insert(m, m.clone(null));
                    case "arguments" -> ((VarInsnNode)m.getPrevious()).var++;
                    case "missing" -> insns.remove(m);
                }
                break;
            }
            var before = bytes(node);
            assertThrows(IllegalStateException.class, () -> GateHooks.install(node));
            assertArrayEquals(before, bytes(node));
        }
    }

    @Test public void intermediaryCallbacksCanBeRenamedAndReordered() throws IOException {
        var original = gate();
        var mapped = new ClassNode();
        String list = "net/minecraft/world/entity/ai/behavior/ShufflingList";
        var names = new Properties();
        names.setProperty("GateBehavior", "net/minecraft/class_4103");
        names.setProperty("ShufflingList", "net/minecraft/class_6032");
        names.setProperty("LivingEntity", "net/minecraft/class_1309");
        names.setProperty("ServerLevel", "net/minecraft/class_3218");
        names.setProperty("GateBehavior.behaviors", "field_18347");
        names.setProperty("GateBehavior$RunningPolicy", "net/minecraft/class_4103$class_4216");
        names.setProperty("GateBehavior.runningPolicy", "field_18346");
        names.setProperty("GateBehavior$RunningPolicy.apply", "method_19559");
        names.setProperty("BehaviorControl.tryStart", "method_18922");
        names.setProperty("ShufflingList.stream", "method_35094");
        var policy = original.name+"$RunningPolicy";
        var startArgs = "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/LivingEntity;J)";
        var mapping = Map.of(
            original.name, names.getProperty("GateBehavior"),
            policy, names.getProperty("GateBehavior$RunningPolicy"),
            policy+".apply(Ljava/util/stream/Stream;"+startArgs+"V", names.getProperty("GateBehavior$RunningPolicy.apply"),
            original.name+".tryStart("+startArgs+"Z", names.getProperty("BehaviorControl.tryStart"),
            original.name+".runningPolicy", names.getProperty("GateBehavior.runningPolicy"),
            list, names.getProperty("ShufflingList"),
            "net/minecraft/world/entity/LivingEntity", names.getProperty("LivingEntity"),
            "net/minecraft/server/level/ServerLevel", names.getProperty("ServerLevel"),
            original.name+".behaviors", names.getProperty("GateBehavior.behaviors"),
            list+".stream()Ljava/util/stream/Stream;", names.getProperty("ShufflingList.stream"));
        original.accept(new ClassRemapper(mapped, new SimpleRemapper(org.objectweb.asm.Opcodes.ASM9, mapping)));
        for (var method : mapped.methods) {
            if (method.name.equals("tickOrStop")) method.name = "method_18923";
            if (method.name.equals("doStop")) method.name = "method_18925";
        }
        Collections.reverse(mapped.methods);
        var invalid = new Properties(names);
        invalid.setProperty("ShufflingList.stream", "unmapped");
        var before = bytes(mapped);
        assertThrows(IllegalStateException.class, () -> GateHooks.install(mapped, invalid));
        assertArrayEquals(before, bytes(mapped));
        assertEquals(4, GateHooks.install(mapped, names));
        assertThrows(IllegalStateException.class, () -> GateHooks.install(mapped, names));
    }
}
