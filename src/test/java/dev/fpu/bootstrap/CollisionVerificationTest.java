package dev.fpu.bootstrap;

import dev.fpu.hot.CollisionCursor;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import java.util.function.BiFunction;
import net.minecraft.core.Cursor3D;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import static org.junit.Assert.*;

public final class CollisionVerificationTest {
    private static void compare(int x, int y, int z, int w, int h, int d) {
        int x1 = x+w-1, y1 = y+h-1, z1 = z+d-1;
        Cursor3D vanilla = new Cursor3D(x,y,z,x1,y1,z1);
        CollisionCursor fast = new CollisionCursor(x,y,z,x1,y1,z1);
        // For inverted or overflowing boxes the original can require billions
        // of advances. Check a bounded prefix there, including signed wrap.
        for (int i=0; i<4096; i++) {
            assertEquals(vanilla.nextX(),fast.nextX());
            assertEquals(vanilla.nextY(),fast.nextY());
            assertEquals(vanilla.nextZ(),fast.nextZ());
            assertEquals(vanilla.getNextType(),fast.getNextType());
            boolean step = vanilla.advance();
            assertEquals(step,fast.advance());
            if (!step) {
                assertFalse(fast.advance());
                assertEquals(vanilla.getNextType(),fast.getNextType());
                return;
            }
        }
        assertTrue(w<=0 || h<=0 || d<=0 || (long)w*h*d>=4096);
    }

    @Test public void matchesEveryCoordinateAndBoundaryInTraversalOrder() {
        var random = new Random(2641);
        for (int w=1; w<=12; w++) for (int h=1; h<=12; h++) for (int d=1; d<=12; d++)
            compare(random.nextInt(),random.nextInt(),random.nextInt(),w,h,d);
        compare(-3,7,-6,0,2,3);
        compare(-3,7,-6,2,-3,6);
        compare(-3,7,-6,-4,-3,6);
        compare(Integer.MAX_VALUE,Integer.MIN_VALUE,-1,3,2,1);
        compare(0,0,0,Integer.MIN_VALUE,1,1);
        compare(0,0,0,65536,65536,1);
        compare(0,0,0,65537,65537,1);
    }

    @Test public void lazyShapeIsLocalAndUsesTheOriginalShapeBuilder() {
        for (AABB box : List.of(new AABB(1,2,3,1,3,4), new AABB(0,0,0,1,1,1),
                new AABB(0,0,0,1,.5,1), new AABB(-15.75,-3,9,17.81,4,10.25))) {
            var cursor = new CollisionCursor(0,0,0,5,5,5);
            var shape = cursor.entityShape(box);
            assertSame(shape,cursor.entityShape(box));
            assertFalse(Shapes.joinIsNotEmpty(Shapes.create(box),shape,BooleanOp.NOT_SAME));
        }
    }

    private static ClassNode original() throws Exception {
        var node = new ClassNode();
        try (var in = CollisionVerificationTest.class.getResourceAsStream(
                "/net/minecraft/world/level/BlockCollisions.class")) {
            new ClassReader(in).accept(node,0);
        }
        return node;
    }

    private static List<String> callbacks(ClassNode node) {
        var result = new ArrayList<String>();
        for (var method : node.methods) if (method.name.equals("computeNext"))
            for (var i : method.instructions) if (i instanceof MethodInsnNode m &&
                    !m.owner.equals("net/minecraft/core/Cursor3D") && !m.owner.equals("dev/fpu/hot/CollisionCursor"))
                result.add(m.owner + "." + m.name + m.desc);
        return result;
    }

    private static Class<?> define(ClassNode node) {
        var writer = new ClassWriter(0);
        node.accept(writer);
        var bytes = writer.toByteArray();
        class Loader extends ClassLoader {
            Loader() { super(CollisionVerificationTest.class.getClassLoader()); }
            Class<?> load() { return defineClass(null,bytes,0,bytes.length); }
        }
        return new Loader().load();
    }

    @Test public void transformVerifiesAndRetainsEveryOtherCall() throws Exception {
        var node = original();
        var expected = callbacks(node);
        assertEquals(7,CollisionHooks.install(node));
        assertEquals(expected,callbacks(node));
        assertEquals(2,define(node).getDeclaredConstructors().length);
        assertThrows(IllegalStateException.class,()->CollisionHooks.install(node));
    }

    @Test public void legacyMappingsKeepHelperMethodsNamedAndGameTypesMapped() throws Exception {
        // Use synthetic names to exercise linkage even when only the named
        // compile API is installed. The loader audit reads the real 1.x jars.
        var source = original();
        source.methods.removeIf(m -> m.name.equals("<init>") && m.desc.contains("/entity/Entity;"));
        var symbols = new Properties();
        symbols.setProperty("target","fabric-1.21.1");
        for (String type : List.of("BlockCollisions","Entity","Cursor3D","Shapes","VoxelShape","AABB","CollisionGetter"))
            symbols.setProperty(type,"test/" + type);
        for (String field : List.of("box","cursor","entityShape"))
            symbols.setProperty("BlockCollisions." + field, "field_" + field);
        for (String method : List.of("advance","nextX","nextY","nextZ","getNextType"))
            symbols.setProperty("Cursor3D." + method, "method_" + method);
        symbols.setProperty("Shapes.create","method_create");
        var node = new ClassNode();
        source.accept(new ClassRemapper(node,new Remapper(Opcodes.ASM9) {
            private String simple(String type) { return type.substring(type.lastIndexOf('/') + 1); }
            @Override public String map(String type) {
                // The single initializing constructor on 1.x accepts an Entity.
                if (simple(type).equals("CollisionContext")) return symbols.getProperty("Entity");
                return symbols.getProperty(simple(type),type);
            }
            @Override public String mapFieldName(String owner, String name, String desc) {
                return symbols.getProperty(simple(owner) + "." + name,name);
            }
            @Override public String mapMethodName(String owner, String name, String desc) {
                return symbols.getProperty(simple(owner) + "." + name,name);
            }
        }));
        var wrong = new Properties(symbols);
        wrong.setProperty("target","fabric-26.4.1");
        assertThrows(IllegalStateException.class,()->CollisionHooks.install(node,wrong));
        assertEquals(7,CollisionHooks.install(node,symbols));
        var calls = new ArrayList<String>();
        for (var method : node.methods) for (var i : method.instructions) {
            if (i instanceof MethodInsnNode m && m.owner.equals("dev/fpu/hot/CollisionCursor"))
                calls.add(m.name + m.desc);
            if (i instanceof FieldInsnNode f && f.owner.equals(node.name)) {
                assertNotEquals("field_entityShape",f.name);
                assertNotEquals("cursor",f.name);
                assertNotEquals("box",f.name);
            }
        }
        assertEquals(List.of("<init>(IIIIII)V","advance()Z","nextX()I","nextY()I","nextZ()I",
                "getNextType()I","entityShape(Ltest/AABB;)Ltest/VoxelShape;"), calls);
    }

    private static List<Long> chunkCalls(Class<?> type, AABB box) throws Exception {
        var calls = new ArrayList<Long>();
        var world = Proxy.newProxyInstance(CollisionGetter.class.getClassLoader(),
                new Class<?>[]{CollisionGetter.class}, (self,method,args)-> {
                    assertEquals("getChunkForCollisions",method.getName());
                    calls.add(((long)(int)args[0]<<32) | ((int)args[1]&0xffffffffL));
                    return null;
                });
        var constructor = type.getConstructor(CollisionGetter.class,CollisionContext.class,
                AABB.class,boolean.class,BiFunction.class);
        var iterator = (Iterator<?>)constructor.newInstance(world,null,box,false,null);
        assertFalse(iterator.hasNext());
        assertFalse(iterator.hasNext());
        assertFalse(calls.isEmpty());
        return calls;
    }

    // A null chunk is never cached. Isolate the cursor test from versions whose
    // ChunkPos static initializer requires the entire server registry bootstrap.
    public static long pack(int x, int z) { return (x & 0xffffffffL) | ((long)z << 32); }

    @Test public void transformedIteratorPreservesChunkCallsAcrossSectionEdges() throws Exception {
        var node = original();
        for (var method : node.methods) if (method.name.equals("getChunk"))
            for (var i : method.instructions) if (i instanceof MethodInsnNode m &&
                    m.owner.endsWith("/ChunkPos") && m.desc.equals("(II)J")) {
                m.owner = CollisionVerificationTest.class.getName().replace('.','/');
                m.name = "pack";
            }
        var control = define(node);
        CollisionHooks.install(node);
        var transformed = define(node);
        for (var box : List.of(new AABB(-1.25,-53,15.5,.25,-51,16.1),
                new AABB(-16,64,-32,-16,64,-32),new AABB(15.99,64,15.99,17,67,18))) {
            assertEquals(chunkCalls(control,box),chunkCalls(transformed,box));
        }
    }

    @Test public void changedCursorOrShapeCallRejectsBeforeEditing() throws Exception {
        for (String broken : List.of("advance","nextX","nextY","nextZ","getNextType","create")) {
            var node = original();
            for (var method : node.methods) for (var i : method.instructions)
                if (i instanceof MethodInsnNode m && m.name.equals(broken)) m.name = "unexpected";
            assertThrows(IllegalStateException.class,()->CollisionHooks.install(node));
            assertTrue(node.fields.stream().anyMatch(f->f.name.equals("cursor") &&
                    f.desc.equals("Lnet/minecraft/core/Cursor3D;")));
        }
    }
}
