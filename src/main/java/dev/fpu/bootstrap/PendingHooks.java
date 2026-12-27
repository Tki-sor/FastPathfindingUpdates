package dev.fpu.bootstrap;

import java.util.Properties;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/** Lazily materialize only sendBlockUpdated's private list of accepted navigations. */
final class PendingHooks {
    private static final String ARRAY = "it/unimi/dsi/fastutil/objects/ObjectArrayList";
    private static final String LIST = "java/util/List";
    private static final String ITER = "java/util/Iterator";
    private static final String QUERY = "dev/fpu/Query";
    private static final String HELPER = "dev/fpu/hot/PendingList";
    private final Properties names;
    private AbstractInsnNode at;

    private PendingHooks(Properties names) { this.names = names; }

    private static void require(boolean ok, String reason) {
        if (!ok) throw new IllegalStateException("FPU unexpected pending navigation list: " + reason);
    }

    private static AbstractInsnNode next(AbstractInsnNode i) {
        do { i = i.getNext(); } while (i != null && i.getOpcode() < 0);
        return i;
    }

    private AbstractInsnNode take(int opcode) {
        require(at != null && at.getOpcode() == opcode, "expected opcode " + opcode);
        var instruction = at;
        at = next(at);
        return instruction;
    }

    private MethodInsnNode call(int opcode, String owner, String name, String desc) {
        var m = (MethodInsnNode)take(opcode);
        require(m.owner.equals(owner) && m.name.equals(name) && m.desc.equals(desc)
                && m.itf == (opcode == INVOKEINTERFACE), owner + "." + name);
        return m;
    }

    private void load(int slot) {
        require(((VarInsnNode)take(ALOAD)).var == slot, "load slot " + slot);
    }

    private int store() { return ((VarInsnNode)take(ASTORE)).var; }

    private void cast(String type) {
        require(((TypeInsnNode)take(CHECKCAST)).desc.equals(type), "cast " + type);
    }

    private AbstractInsnNode target(int opcode) {
        var branch = (JumpInsnNode)take(opcode);
        require(branch.label != null, "missing branch target");
        return next(branch.label);
    }

    private String name(String owner, String key) { return names.getProperty(owner + "." + key,key); }

    static int install(ClassNode node, Properties names) {
        String owner = names.getProperty("ServerLevel","net/minecraft/server/level/ServerLevel");
        String pos = "L" + names.getProperty("BlockPos","net/minecraft/core/BlockPos") + ";";
        String state = "L" + names.getProperty("BlockState","net/minecraft/world/level/block/state/BlockState") + ";";
        String target = names.getProperty("ServerLevel.sendBlockUpdated","sendBlockUpdated");
        String desc = "(" + pos + state + state + "I)V";
        var methods = node.methods.stream().filter(m -> m.name.equals(target) && m.desc.equals(desc)).toList();
        require(node.name.equals(owner) && methods.size() == 1 && (methods.get(0).access & ACC_STATIC) == 0, "target");
        return new PendingHooks(names).transform(methods.get(0),owner,pos);
    }

    private int transform(MethodNode method, String owner, String pos) {
        var code = method.instructions;
        String mob = names.getProperty("Mob","net/minecraft/world/entity/Mob");
        String nav = names.getProperty("PathNavigation","net/minecraft/world/entity/ai/navigation/PathNavigation");
        for (var i : code) if (i instanceof TypeInsnNode t && t.desc.equals(ARRAY)) {
            require(at == null && t.getOpcode() == NEW, "allocation count");
            at = t;
        }
        var create = take(NEW);
        var dup = take(DUP);
        var init = call(INVOKESPECIAL,ARRAY,"<init>","()V");
        var assignment = at;
        int list = store();
        require(list > 4 && list < method.maxLocals, "list slot");

        // Accept the pristine method for offline audits and both LoopHooks
        // forms. The measured path leaves the list on the stack for selected().
        load(0);
        var set = (FieldInsnNode)take(GETFIELD);
        require(set.owner.equals(owner) && set.name.equals(name("ServerLevel","navigatingMobs"))
                && set.desc.equals("Ljava/util/Set;"), "navigation source");
        int query = -1;
        if (at != null && at.getOpcode() == INVOKEINTERFACE) {
            call(INVOKEINTERFACE,"java/util/Set","iterator","()Ljava/util/Iterator;");
        } else {
            load(0);
            load(1);
            String args = "(Ljava/util/Set;L" + owner + ";" + pos + ")";
            if (at instanceof MethodInsnNode m && m.name.equals("fast")) {
                call(INVOKESTATIC,QUERY,"fast",args + "Ljava/util/Iterator;");
            } else {
                call(INVOKESTATIC,QUERY,"open",args + "L" + QUERY + ";");
                take(DUP);
                query = store();
                call(INVOKEVIRTUAL,QUERY,"iterator","()Ljava/util/Iterator;");
            }
        }
        int source = store();
        var firstLoop = at;
        load(source);
        call(INVOKEINTERFACE,ITER,"hasNext","()Z");
        var selected = target(IFEQ);
        load(source);
        call(INVOKEINTERFACE,ITER,"next","()Ljava/lang/Object;");
        cast(mob);
        int entity = store();
        load(entity);
        call(INVOKEVIRTUAL,mob,name("Mob","getNavigation"),"()L" + nav + ";");
        int navigation = store();
        load(navigation);
        load(1);
        call(INVOKEVIRTUAL,nav,name("PathNavigation","shouldRecomputePath"),"(" + pos + ")Z");
        if (query >= 0) {
            take(DUP);
            load(query);
            load(entity);
            load(navigation);
            call(INVOKESTATIC,QUERY,"checked","(ZL" + QUERY + ";L" + mob + ";L" + nav + ";)V");
        }
        var skip = target(IFEQ);
        var appendRead = at;
        load(list);
        load(navigation);
        var add = call(INVOKEINTERFACE,LIST,"add","(Ljava/lang/Object;)Z");
        var discard = take(POP);
        require(at == skip && target(GOTO) == firstLoop && at == selected, "predicate or selection loop");
        load(0);
        take(ICONST_1);
        var flag = (FieldInsnNode)take(PUTFIELD);
        require(flag.owner.equals(owner) && flag.desc.equals("Z"), "phase flag");
        var iteratorRead = at;
        load(list);
        if (query >= 0) {
            load(query);
            call(INVOKEVIRTUAL,QUERY,"selected","()V");
        }
        var iterator = call(INVOKEINTERFACE,LIST,"iterator","()Ljava/util/Iterator;");
        int pending = store();
        var secondLoop = at;
        load(pending);
        call(INVOKEINTERFACE,ITER,"hasNext","()Z");
        var finished = target(IFEQ);
        load(pending);
        call(INVOKEINTERFACE,ITER,"next","()Ljava/lang/Object;");
        cast(nav);
        int accepted = store();
        load(accepted);
        call(INVOKEVIRTUAL,nav,name("PathNavigation","recomputePath"),"()V");
        require(target(GOTO) == secondLoop && at == finished, "recompute loop");
        cleanup(flag);
        var handlers = method.tryCatchBlocks.stream().filter(b -> b.type == null
                && next(b.start) == selected && next(b.end) == finished).toList();
        require(handlers.size() == 1, "recompute exception range");
        at = next(handlers.get(0).handler);
        int failure = store();
        cleanup(flag);
        load(failure);
        take(ATHROW);

        // No aliases, captures, slot reuse or extra reads may observe null.
        for (var i : code) {
            if (i instanceof VarInsnNode v && v.var == list)
                require(i == assignment || i == appendRead || i == iteratorRead, "list access");
            if (i instanceof IincInsnNode inc) require(inc.var != list, "list increment");
            if (i instanceof VarInsnNode v && v.var == list - 1)
                require(v.getOpcode() != LSTORE && v.getOpcode() != DSTORE
                        && v.getOpcode() != LLOAD && v.getOpcode() != DLOAD, "wide list access");
            if (i instanceof MethodInsnNode m && (m.owner.equals(ARRAY) || m.owner.equals(LIST)))
                require(i == init || i == add || i == iterator, "extra list call");
        }

        // The stack is unchanged at each original frame. Preserve both loops,
        // the successful predicate branch, every label and the finally ranges.
        code.set(create,new InsnNode(ACONST_NULL));
        code.remove(dup);
        code.remove(init);
        code.set(add,new MethodInsnNode(INVOKESTATIC,HELPER,"add",
                "(Ljava/util/List;Ljava/lang/Object;)L" + ARRAY + ";",false));
        code.set(discard,new VarInsnNode(ASTORE,list));
        code.set(iterator,new MethodInsnNode(INVOKESTATIC,HELPER,"iterator","(Ljava/util/List;)Ljava/util/Iterator;",false));
        return 3;
    }

    private void cleanup(FieldInsnNode flag) {
        load(0);
        take(ICONST_0);
        var clear = (FieldInsnNode)take(PUTFIELD);
        require(clear.owner.equals(flag.owner) && clear.name.equals(flag.name)
                && clear.desc.equals(flag.desc), "cleanup flag");
    }
}
