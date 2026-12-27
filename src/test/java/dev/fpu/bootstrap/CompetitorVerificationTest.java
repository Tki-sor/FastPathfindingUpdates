package dev.fpu.bootstrap;

import dev.fpu.hot.CompetitorLoop;
import java.io.InputStream;
import java.util.*;
import java.util.function.*;
import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.*;
import static org.junit.Assert.*;

public class CompetitorVerificationTest {
    private static List<String> visit(List<Integer> nearby, boolean optimized) {
        var calls = new ArrayList<String>();
        var jobs = new HashSet<>(List.of(1,2,3,4));
        Predicate<Integer> other = i -> { calls.add("other " + i); return i != 1; };
        Function<Integer,Integer> cast = i -> { calls.add("cast " + i); return i; };
        Predicate<Integer> alive = i -> { calls.add("alive " + i); return i != 5; };
        Predicate<Integer> site = i -> { calls.add("site " + i); return jobs.contains(i); };
        BinaryOperator<Integer> choose = (a,b) -> {
            calls.add("choose " + a + " " + b);
            // Ties favor the second candidate. Later duplicate visits must see
            // the loss of the job immediately, not after finishing the pass.
            boolean first = a / 2 > b / 2;
            jobs.remove(first ? b : a);
            return first ? a : b;
        };
        int result = optimized ? CompetitorLoop.scan(nearby,other,cast,alive,site,1,choose)
                : nearby.stream().filter(other).map(cast).filter(alive).filter(site).reduce(1,choose);
        calls.add("winner " + result);
        return calls;
    }

    @Test public void matchesEveryPredicateAndSideEffect() {
        var random = new Random(261204);
        for (int i = 0; i < 500; i++) {
            var nearby = new ArrayList<Integer>();
            for (int n = random.nextInt(100); n > 0; n--) nearby.add(random.nextInt(7));
            assertEquals(visit(nearby,false),visit(nearby,true));
            assertEquals(visit(nearby,false),visit(List.copyOf(nearby),true));
        }
    }

    private static ClassNode competitor() throws Exception {
        var node = new ClassNode();
        String name = "/net/minecraft/world/entity/ai/behavior/PoiCompetitorScan.class";
        try (InputStream in = CompetitorVerificationTest.class.getResourceAsStream(name)) {
            new ClassReader(Objects.requireNonNull(in)).accept(node,0);
        }
        return node;
    }

    @Test public void scanRejectsDriftAndDuplicateInstallation() throws Exception {
        var node = competitor();
        assertEquals(6,CompetitorHooks.install(node));
        assertThrows(IllegalStateException.class,() -> CompetitorHooks.install(node));
        var pipeline = node.methods.stream().filter(m -> m.name.equals("lambda$create$3")).findFirst().orElseThrow();
        int calls = 0, lambdas = 0;
        for (var i : pipeline.instructions) {
            if (i instanceof InvokeDynamicInsnNode) lambdas++;
            if (i instanceof MethodInsnNode m && m.owner.equals("dev/fpu/hot/CompetitorLoop")) calls++;
        }
        assertEquals(5,lambdas);
        assertEquals(1,calls);
    }

    @Test public void intermediaryCallbackKeepsBothOwnerReadsAndRejectsDuplicateSources() throws Exception {
        var node = competitor();
        var names = new Properties();
        node.name = "net/minecraft/class_5326";
        names.setProperty("PoiCompetitorScan", node.name);
        var pipeline = node.methods.stream().filter(m -> m.name.equals("lambda$create$3")).findFirst().orElseThrow();
        pipeline.name = "method_47011";
        node.methods.add(pipeline);
        assertThrows(IllegalStateException.class, () -> CompetitorHooks.install(node, names));
        node.methods.remove(node.methods.size() - 1);
        var loads = new ArrayList<VarInsnNode>();
        for (var insn : pipeline.instructions) if (insn instanceof VarInsnNode v && v.var == 2) loads.add(v);
        assertEquals(2, loads.size());
        loads.get(1).var = 1;
        assertThrows(IllegalStateException.class, () -> CompetitorHooks.install(node, names));
        loads.get(1).var = 2;
        assertEquals(6, CompetitorHooks.install(node, names));
    }
}
