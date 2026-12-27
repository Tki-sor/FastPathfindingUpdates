package dev.fpu.bootstrap;

import java.util.*;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/**
 * Keep the exact call (including its receiver), its result branch, and both loops in situ.
 * A fresh local holds the query so recursion or a thrown exception cannot poison a later call.
 */
final class LoopHooks {
    private static final String QUERY = "dev/fpu/Query";
    private final Properties names;
    LoopHooks(Properties names) { this.names = names; }
    private String name(String owner, String method) { return names.getProperty(owner+"."+method, method); }
    private String type(String key) { return Objects.requireNonNull(names.getProperty(key), key); }
    private String ref(String key) { return "L"+type(key)+";"; }
    private static void require(boolean ok, String what) {
        if (!ok) throw new IllegalStateException("FPU unexpected sendBlockUpdated bytecode: " + what);
    }
    private static AbstractInsnNode code(AbstractInsnNode n, boolean forward) {
        do { n = forward ? n.getNext() : n.getPrevious(); } while (n != null && n.getOpcode() < 0);
        return n;
    }
    private static MethodInsnNode unique(MethodNode method, String owner, String name, String desc) {
        MethodInsnNode found = null;
        for (var i : method.instructions) if (i instanceof MethodInsnNode m && m.owner.equals(owner)
                && m.name.equals(name) && m.desc.equals(desc)) {
            require(found == null, "duplicate " + name);
            found = m;
        }
        require(found != null, "missing " + owner+"."+name+desc);
        return found;
    }
    private static int local(AbstractInsnNode i, int op) {
        require(i instanceof VarInsnNode && i.getOpcode() == op, "missing local");
        return ((VarInsnNode)i).var;
    }
    private static MethodInsnNode hook(String method, String desc) {
        return new MethodInsnNode(INVOKEVIRTUAL, QUERY, method, desc, false);
    }
    void install(ClassNode node) {
        install(node, false);
    }
    void install(ClassNode node, boolean fast) {
        String desc = "("+ref("BlockPos")+ref("BlockState")+ref("BlockState")+"I)V";
        var targets = node.methods.stream().filter(m -> m.name.equals(name("ServerLevel","sendBlockUpdated"))
                && m.desc.equals(desc)).toList();
        require(targets.size()==1 && node.name.equals(type("ServerLevel")), "target "+node.name+" "+targets.size());
        var method = targets.get(0);
        var insns = method.instructions;
        var source = unique(method,"java/util/Set","iterator","()Ljava/util/Iterator;");
        require(code(source,false) instanceof FieldInsnNode f && f.getOpcode()==GETFIELD && f.owner.equals(node.name)
                && f.name.equals(name("ServerLevel","navigatingMobs")) && f.desc.equals("Ljava/util/Set;"), "changed source");
        var get = unique(method,type("Mob"),name("Mob","getNavigation"),"()"+ref("PathNavigation"));
        var check = unique(method,type("PathNavigation"),name("PathNavigation","shouldRecomputePath"),"("+ref("BlockPos")+")Z");
        var second = unique(method,"java/util/List","iterator","()Ljava/util/Iterator;");
        var recalc = unique(method,type("PathNavigation"),name("PathNavigation","recomputePath"),"()V");
        require(insns.indexOf(source)<insns.indexOf(get) && insns.indexOf(get)<insns.indexOf(check)
                && insns.indexOf(check)<insns.indexOf(second) && insns.indexOf(second)<insns.indexOf(recalc), "phase order");
        int mob = local(code(get,false), ALOAD), nav = local(code(get,true), ASTORE);
        require(local(code(check,false), ALOAD)==1 && local(code(code(check,false),false), ALOAD)==nav,
                "predicate arguments");
        JumpInsnNode branch = null;
        for (var i=second.getNext(); i!=recalc; i=i.getNext()) if (i.getOpcode()==IFEQ) {
            require(branch==null, "second loop exit");
            branch=(JumpInsnNode)i;
        }
        require(branch != null && insns.indexOf(branch.label)>insns.indexOf(recalc), "missing loop exit");
        var done = code(branch.label,true);
        require(done != null && local(done,ALOAD)==0, "recompute cleanup");
        var zero = code(done,true);
        require(zero != null && zero.getOpcode()==ICONST_0, "cleanup value");
        var clear = code(zero,true);
        require(clear instanceof FieldInsnNode field && field.getOpcode()==PUTFIELD &&
                field.owner.equals(node.name) && field.desc.equals("Z"), "cleanup flag");
        method.maxStack += fast ? 2 : 5;
        var before = new InsnList();
        before.add(new VarInsnNode(ALOAD,0));
        before.add(new VarInsnNode(ALOAD,1));
        System.out.println("[FPU] linked " + node.name + "." + method.name + desc +
                " source=1 check=1 recompute=1 fast=" + fast);
        if (fast) {
            // No frame, counters or per-mob callbacks in normal play.
            insns.insertBefore(source,before);
            insns.set(source,new MethodInsnNode(INVOKESTATIC,QUERY,"fast",
                    "(Ljava/util/Set;"+ref("ServerLevel")+ref("BlockPos")+")Ljava/util/Iterator;",false));
            return;
        }
        int q = method.maxLocals++;
        before.add(new MethodInsnNode(INVOKESTATIC,QUERY,"open",
                "(Ljava/util/Set;"+ref("ServerLevel")+ref("BlockPos")+")L"+QUERY+";",false));
        before.add(new InsnNode(DUP));
        before.add(new VarInsnNode(ASTORE,q));
        insns.insertBefore(source,before);
        insns.set(source,hook("iterator","()Ljava/util/Iterator;"));
        var after = new InsnList();
        after.add(new InsnNode(DUP));
        after.add(new VarInsnNode(ALOAD,q));
        after.add(new VarInsnNode(ALOAD,mob));
        after.add(new VarInsnNode(ALOAD,nav));
        after.add(new MethodInsnNode(INVOKESTATIC,QUERY,"checked","(ZL"+QUERY+";"+ref("Mob")+ref("PathNavigation")+")V",false));
        insns.insert(check,after);
        insns.insertBefore(second,new VarInsnNode(ALOAD,q));
        insns.insertBefore(second,hook("selected","()V"));
        var finish = new InsnList();
        finish.add(new VarInsnNode(ALOAD,q));
        finish.add(hook("finished","()V"));
        insns.insert(clear,finish);
    }
}
