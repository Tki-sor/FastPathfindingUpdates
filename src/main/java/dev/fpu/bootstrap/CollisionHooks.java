package dev.fpu.bootstrap;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/** Validate the complete version-specific layout before changing the iterator. */
final class CollisionHooks {
    private static final String FAST = "dev/fpu/hot/CollisionCursor";
    private static final List<String> CALLS = List.of("<init>", "advance", "nextX", "nextY", "nextZ", "getNextType");
    private static final List<String> DESCS = List.of("(IIIIII)V", "()Z", "()I", "()I", "()I", "()I");

    private static void require(boolean ok, String what) {
        if (!ok) throw new IllegalStateException("FPU unexpected BlockCollisions bytecode: " + what);
    }

    private static AbstractInsnNode previous(AbstractInsnNode i) {
        do { i = i.getPrevious(); } while (i != null && i.getOpcode() < 0);
        return i;
    }

    private static void load(AbstractInsnNode i, int slot) {
        require(i instanceof VarInsnNode v && v.getOpcode() == ALOAD && v.var == slot, "local " + slot);
    }

    private static FieldNode field(ClassNode node, String name, String desc) {
        var matches = node.fields.stream().filter(f -> f.name.equals(name) && f.desc.equals(desc)).toList();
        require(matches.size() == 1 && (matches.get(0).access & (ACC_PRIVATE | ACC_FINAL | ACC_STATIC))
                == (ACC_PRIVATE | ACC_FINAL), name);
        return matches.get(0);
    }

    static int install(ClassNode node) {
        return install(node, new Properties());
    }

    static int install(ClassNode node, Properties symbols) {
        String owner = symbols.getProperty("BlockCollisions", "net/minecraft/world/level/BlockCollisions");
        String cursorType = symbols.getProperty("Cursor3D", "net/minecraft/core/Cursor3D");
        String shapes = symbols.getProperty("Shapes", "net/minecraft/world/phys/shapes/Shapes");
        String shapeDesc = "L" + symbols.getProperty("VoxelShape", "net/minecraft/world/phys/shapes/VoxelShape") + ";";
        String boxDesc = "L" + symbols.getProperty("AABB", "net/minecraft/world/phys/AABB") + ";";
        // 1.x initializes the fields in the Entity constructor. In 26.x that
        // constructor delegates to the overload taking a CollisionContext.
        String context = symbols.getProperty("target", "").contains("-1.")
                ? symbols.getProperty("Entity", "net/minecraft/world/entity/Entity")
                : symbols.getProperty("CollisionContext", "net/minecraft/world/phys/shapes/CollisionContext");
        String ctorDesc = "(L" + symbols.getProperty("CollisionGetter", "net/minecraft/world/level/CollisionGetter")
                + ";L" + context + ";" + boxDesc + "ZLjava/util/function/BiFunction;)V";
        require(node.name.equals(owner), node.name);
        var cursor = field(node, symbols.getProperty("BlockCollisions.cursor", "cursor"), "L" + cursorType + ";");
        var shape = field(node, symbols.getProperty("BlockCollisions.entityShape", "entityShape"), shapeDesc);
        var box = field(node, symbols.getProperty("BlockCollisions.box", "box"), boxDesc);
        var fields = new ArrayList<FieldInsnNode>();
        var calls = new ArrayList<MethodInsnNode>();
        TypeInsnNode allocation = null;
        MethodNode init = null, compute = null;
        FieldInsnNode store = null, read = null;
        for (var method : node.methods) {
            boolean ctor = method.name.equals("<init>") && method.desc.equals(ctorDesc);
            boolean loop = method.name.equals("computeNext") && method.desc.equals("()Ljava/lang/Object;");
            for (var i : method.instructions) {
                if (i instanceof FieldInsnNode f && f.owner.equals(owner)) {
                    if (f.name.equals(shape.name)) {
                        require(f.desc.equals(shapeDesc), "entityShape descriptor");
                        if (ctor && f.getOpcode() == PUTFIELD && store == null) {
                            store = f;
                            init = method;
                        } else if (loop && f.getOpcode() == GETFIELD && read == null) {
                            read = f;
                            compute = method;
                        } else throw new IllegalStateException("FPU unexpected entityShape access");
                    } else if (f.name.equals(cursor.name)) {
                        require(f.desc.equals(cursor.desc) && (ctor && f.getOpcode() == PUTFIELD
                                || loop && f.getOpcode() == GETFIELD), "cursor use");
                        fields.add(f);
                    }
                } else if (i instanceof TypeInsnNode t && t.desc.equals(cursorType)) {
                    require(ctor && t.getOpcode() == NEW && allocation == null, "cursor allocation");
                    allocation = t;
                } else if (i instanceof MethodInsnNode m && m.owner.equals(cursorType)) {
                    require(ctor && m.getOpcode() == INVOKESPECIAL || loop && m.getOpcode() == INVOKEVIRTUAL,
                            "cursor call " + m.name);
                    calls.add(m);
                }
            }
        }
        require(allocation != null && fields.size() == CALLS.size() && calls.size() == CALLS.size(), "cursor call count");
        for (int i=0; i<calls.size(); i++) {
            String named = CALLS.get(i);
            String mapped = i == 0 ? named : symbols.getProperty("Cursor3D." + named, named);
            var call = calls.get(i);
            require(call.name.equals(mapped) && call.desc.equals(DESCS.get(i)), "cursor call " + named);
        }
        require(previous(fields.get(0)) == calls.get(0), "cursor store");
        for (int i=1; i<calls.size(); i++) require(previous(calls.get(i)) == fields.get(i), "cursor receiver");
        require(store != null && read != null, "missing entityShape access");
        var create = previous(store);
        require(create instanceof MethodInsnNode m && m.getOpcode() == INVOKESTATIC && m.owner.equals(shapes)
                && m.name.equals(symbols.getProperty("Shapes.create", "create"))
                && m.desc.equals("(" + boxDesc + ")" + shapeDesc), "shape construction");
        var argument = previous(create);
        load(argument, 3);
        var receiver = previous(argument);
        load(receiver, 0);
        load(previous(read), 0);

        // The only mutable state is in the new per-iterator cursor. The exact
        // join, block lookups, collision context and result callbacks stay intact.
        cursor.desc = "L"+FAST+";";
        allocation.desc = FAST;
        for (var f : fields) f.desc = cursor.desc;
        for (int i=0; i<calls.size(); i++) {
            // The helper is compiled with stable method names in every namespace.
            calls.get(i).owner = FAST;
            calls.get(i).name = CALLS.get(i);
        }
        node.fields.remove(shape);
        for (var i : List.of(receiver,argument,create,store)) init.instructions.remove(i);
        var lazy = new InsnList();
        lazy.add(new FieldInsnNode(GETFIELD,owner,cursor.name,cursor.desc));
        lazy.add(new VarInsnNode(ALOAD,0));
        lazy.add(new FieldInsnNode(GETFIELD,owner,box.name,boxDesc));
        lazy.add(new MethodInsnNode(INVOKEVIRTUAL,FAST,"entityShape","(" + boxDesc + ")" + shapeDesc,false));
        compute.instructions.insertBefore(read,lazy);
        compute.instructions.remove(read);
        compute.maxStack++;
        return calls.size()+1;
    }

    private CollisionHooks() {}
}
