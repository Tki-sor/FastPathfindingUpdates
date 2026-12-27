package dev.fpu.bootstrap;

import dev.fpu.hot.PendingList;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.*;
import org.junit.Test;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.MethodRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.*;
import static org.junit.Assert.*;
import static org.objectweb.asm.Opcodes.*;

public final class PendingHooksVerificationTest {
    private static final Properties NAMES = new Properties();
    static {
        NAMES.put("ServerLevel","net/minecraft/server/level/ServerLevel");
        NAMES.put("BlockPos","net/minecraft/core/BlockPos");
        NAMES.put("BlockState","net/minecraft/world/level/block/state/BlockState");
        NAMES.put("Mob","net/minecraft/world/entity/Mob");
        NAMES.put("PathNavigation","net/minecraft/world/entity/ai/navigation/PathNavigation");
    }

    private static ClassNode server(int mode) throws Exception {
        var node = new ClassNode();
        try (var in = PendingHooksVerificationTest.class.getResourceAsStream("/" + NAMES.get("ServerLevel") + ".class")) {
            new ClassReader(in).accept(node,ClassReader.SKIP_DEBUG);
        }
        if (mode != 0) new LoopHooks(NAMES).install(node,mode == 1);
        return node;
    }

    private static MethodNode update(ClassNode server) {
        return server.methods.stream().filter(m -> m.name.equals("sendBlockUpdated")).findFirst().orElseThrow();
    }

    private static TypeInsnNode allocation(MethodNode method) {
        for (var i : method.instructions) if (i instanceof TypeInsnNode t
                && t.getOpcode() == NEW && t.desc.endsWith("/ObjectArrayList")) return t;
        throw new AssertionError();
    }

    private static MethodInsnNode call(MethodNode method, String owner, String name) {
        for (var i : method.instructions) if (i instanceof MethodInsnNode m
                && owner.equals(m.owner) && name.equals(m.name)) return m;
        throw new AssertionError();
    }

    @Test public void helperAllocatesOnlyAfterTheFirstHitAndRetainsDuplicates() {
        assertSame(Collections.emptyIterator(),PendingList.iterator(null));
        var value = new Object();
        var list = PendingList.add(null,value);
        assertSame(ObjectArrayList.class,list.getClass());
        assertSame(list,PendingList.add(list,value));
        assertSame(list,PendingList.add(list,null));
        var it = PendingList.iterator(list);
        assertSame(value,it.next());
        assertSame(value,it.next());
        assertNull(it.next());
        assertFalse(it.hasNext());
        assertNotSame(list,PendingList.add(null,value));
    }

    /** Run the server's two real loops with test doubles for just the game callbacks. */
    private static MethodHandle executable(int mode, boolean optimized) throws Exception {
        var node = server(mode);
        var method = update(node);
        var code = method.instructions;
        var preceding = allocation(method).getPrevious();
        if (optimized) {
            var before = code.toArray();
            var handlers = method.tryCatchBlocks.toArray();
            int locals = method.maxLocals, stack = method.maxStack;
            assertEquals(3,PendingHooks.install(node,NAMES));
            assertEquals(locals,method.maxLocals);
            assertEquals(stack,method.maxStack);
            assertArrayEquals(handlers,method.tryCatchBlocks.toArray());
            assertEquals(before.length-2,code.size());
            assertEquals(6,Arrays.stream(before).filter(i -> !code.contains(i)).count());
            assertEquals(ACONST_NULL,preceding.getNext().getOpcode());
            assertEquals(ASTORE,call(method,"dev/fpu/hot/PendingList","add").getNext().getOpcode());
            assertThrows(IllegalStateException.class,() -> PendingHooks.install(node,NAMES));
        }
        // Trim only the unrelated shape check. Keep the original selection and
        // recomputation loops, branches, writes, callbacks and exception table.
        var start = preceding.getNext();
        while (code.getFirst() != start) code.remove(code.getFirst());
        var aliases = Map.of(
                NAMES.getProperty("ServerLevel"),Type.getInternalName(World.class),
                NAMES.getProperty("BlockPos"),"java/lang/Object",
                NAMES.getProperty("BlockState"),"java/lang/Object",
                NAMES.getProperty("Mob"),Type.getInternalName(Actor.class),
                NAMES.getProperty("PathNavigation"),Type.getInternalName(Route.class),
                "dev/fpu/Query",Type.getInternalName(Probe.class));
        var type = MethodType.methodType(void.class,World.class,Object.class,Object.class,Object.class,int.class);
        var writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        writer.visit(V17,ACC_PUBLIC,"dev/fpu/bootstrap/PendingFixture",null,"java/lang/Object",null);
        var run = writer.visitMethod(ACC_PUBLIC | ACC_STATIC,"run",type.toMethodDescriptorString(),null,null);
        method.accept(new MethodRemapper(run,new SimpleRemapper(ASM9,aliases)));
        writer.visitEnd();
        var lookup = MethodHandles.lookup().defineHiddenClass(writer.toByteArray(),true);
        return lookup.findStatic(lookup.lookupClass(),"run",type);
    }

    public static final class World {
        public final Set<Actor> navigatingMobs = new LinkedHashSet<>();
        public boolean isUpdatingNavigations;
        final List<String> events = new ArrayList<>();
        final RuntimeException failure = new IllegalStateException();
        final MethodHandle update;
        final String action;
        int depth;
        boolean fired;

        World(MethodHandle update, String action, int mask) {
            this.update = update;
            this.action = action;
            // Distinct actors may refer to the exact same navigation.
            var routes = new Route[4];
            for (int i = 0; i < routes.length; i++) routes[i] = new Route(this,i,(mask & (1 << i)) != 0);
            if (mask >= 0) for (int i : List.of(0,1,0,2,3)) navigatingMobs.add(new Actor(routes[i]));
        }

        void event(String event) {
            events.add(depth + " " + isUpdatingNavigations + " " + event);
            if (fired || !action.endsWith(" " + event)) return;
            fired = true;
            if (action.startsWith("throw")) throw failure;
            if (action.startsWith("clear")) navigatingMobs.clear();
            if (action.startsWith("nest")) {
                depth++;
                try { run(); } finally { depth--; }
            }
        }

        void run() {
            try { update.invokeExact(this,(Object)this,(Object)null,(Object)null,0); }
            catch (RuntimeException | Error e) { throw e; }
            catch (Throwable t) { throw new AssertionError(t); }
        }

        List<String> trace() {
            try { run(); }
            catch (RuntimeException ex) {
                assertSame(failure,ex);
                events.add("thrown");
            }
            assertFalse(isUpdatingNavigations);
            return events;
        }
    }

    public static final class Actor {
        final Route route;
        Actor(Route route) { this.route = route; }
        public Route getNavigation() { route.world.event("get " + route.id); return route; }
    }

    public record Route(World world, int id, boolean accepted) {
        public boolean shouldRecomputePath(Object position) {
            assertSame(world,position);
            world.event("check " + id);
            return accepted;
        }
        public void recomputePath() { world.event("recompute " + id); }
    }

    public record Probe(World world) {
        public static Iterator<?> fast(Set<?> source, World world, Object pos) { return source.iterator(); }
        public static Probe open(Set<?> source, World world, Object pos) { return new Probe(world); }
        public Iterator<?> iterator() { return world.navigatingMobs.iterator(); }
        public static void checked(boolean hit, Probe probe, Actor actor, Route navigation) {
            assertSame(actor.route,navigation);
            probe.world.event("checked " + hit);
        }
        public void selected() { world.event("selected"); }
        public void finished() { world.event("finished"); }
    }

    @Test public void actualLoopOrderExceptionsAndReentrancyMatch() throws Exception {
        for (int mode = 0; mode < 3; mode++) {
            var original = executable(mode,false);
            var optimized = executable(mode,true);
            for (int mask = -1; mask < 16; mask++) {
                for (String action : List.of("none","throw get 1","throw check 2","throw recompute 1",
                        "clear recompute 0","nest check 2","nest recompute 1","throw selected","throw checked true")) {
                    assertEquals(mode + " " + mask + " " + action,new World(original,action,mask).trace(),
                            new World(optimized,action,mask).trace());
                }
            }
        }
    }

    @Test public void rejectsChangedLocalsCallsAndControlFlowBeforeAnyEdit() throws Exception {
        for (String fault : List.of("allocation","dup","ctor","assignment","extraRead","extraStore","increment",
                "wide","receiver","argument","owner","add","pop","iterator","selected","secondLoop","finally")) {
            var node = server(2);
            var method = update(node);
            var code = method.instructions;
            var create = allocation(method);
            var dup = create.getNext();
            var init = (MethodInsnNode)dup.getNext();
            var store = (VarInsnNode)init.getNext();
            var add = call(method,"java/util/List","add");
            var iterator = call(method,"java/util/List","iterator");
            switch (fault) {
                case "allocation" -> create.desc = "java/util/ArrayList";
                case "dup" -> code.remove(dup);
                case "ctor" -> init.desc = "(I)V";
                case "assignment" -> store.var++;
                case "extraRead" -> code.insertBefore(create,new VarInsnNode(ALOAD,store.var));
                case "extraStore" -> code.insertBefore(create,new VarInsnNode(ASTORE,store.var));
                case "increment" -> code.insertBefore(create,new IincInsnNode(store.var,1));
                case "wide" -> code.insertBefore(create,new VarInsnNode(DSTORE,store.var-1));
                case "receiver" -> ((VarInsnNode)add.getPrevious().getPrevious()).var++;
                case "argument" -> ((VarInsnNode)add.getPrevious()).var--;
                case "owner" -> add.owner = "java/util/Collection";
                case "add" -> add.desc = "(Ljava/lang/Object;)V";
                case "pop" -> code.set(add.getNext(),new InsnNode(DUP));
                case "iterator" -> iterator.name = "listIterator";
                case "selected" -> call(method,"dev/fpu/Query","selected").name = "finished";
                case "secondLoop" -> call(method,NAMES.getProperty("PathNavigation"),"recomputePath").name = "other";
                case "finally" -> method.tryCatchBlocks.clear();
            }
            var before = code.toArray();
            assertThrows(fault,IllegalStateException.class,() -> PendingHooks.install(node,NAMES));
            assertArrayEquals(fault,before,code.toArray());
        }
    }
}
