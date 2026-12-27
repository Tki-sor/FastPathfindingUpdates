import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;
import static org.objectweb.asm.Opcodes.*;

/**
 * JDK 25 after building the release jars. Include asm-analysis-9.10.1.jar
 * alongside the existing ASM jars in .cache/deps. From the project root:
 * java -Xmx256m -cp ".cache/deps/*" tools/loaders/PendingCheck.java build/pending-check.csv 0.6.0
 *
 * Checks the actual server methods and packaged transformations in memory.
 * BasicVerifier checks operand stacks and local types without loading the game.
 * It does not run Minecraft or the loader's Mixin lifecycle.
 */
class PendingCheck {
    private static final String HELPER = "dev/fpu/hot/PendingList";
    private static final String ARRAY = "it/unimi/dsi/fastutil/objects/ObjectArrayList";
    private final Properties names = new Properties();
    private final Method pending, shape, loop;
    private final Object loops;

    private static Class<?> transform(URLClassLoader loader, String name) throws ClassNotFoundException {
        var type = loader.loadClass("dev.fpu.bootstrap." + name);
        Audit.require(type.getClassLoader() == loader,"not from packaged mod " + name);
        return type;
    }

    private PendingCheck(URLClassLoader loader, String target) throws Exception {
        try (var in = loader.findResource("fpu-symbols.properties").openStream()) { names.load(in); }
        Audit.require(target.equals(names.getProperty("target")),"wrong release jar for " + target);
        var hooks = transform(loader,"LoopHooks");
        var constructor = hooks.getDeclaredConstructor(Properties.class);
        constructor.setAccessible(true);
        loops = constructor.newInstance(names);
        loop = hooks.getDeclaredMethod("install",ClassNode.class,boolean.class);
        shape = transform(loader,"ShapeHooks").getDeclaredMethod("install",ClassNode.class,Properties.class);
        pending = transform(loader,"PendingHooks").getDeclaredMethod("install",ClassNode.class,Properties.class);
        for (var method : List.of(loop,shape,pending)) method.setAccessible(true);
    }

    private byte[] server(String target) throws Exception {
        // Match Audit's patched jar precedence and intermediary cache.
        var servers = Audit.class.getDeclaredMethod("servers",String.class);
        servers.setAccessible(true);
        for (var path : (List<?>)servers.invoke(null,target)) {
            try (var zip = new ZipFile(((Path)path).toFile())) {
                var entry = zip.getEntry(names.getProperty("ServerLevel") + ".class");
                if (entry != null) try (var in = zip.getInputStream(entry)) { return in.readAllBytes(); }
            }
        }
        throw new IOException("Missing ServerLevel for " + target);
    }

    private static boolean call(AbstractInsnNode i, int opcode, String owner, String name, String desc) {
        return i instanceof MethodInsnNode m && m.getOpcode() == opcode && m.itf == (opcode == INVOKEINTERFACE)
                && m.owner.equals(owner) && m.name.equals(name) && m.desc.equals(desc);
    }

    private static void edits(AbstractInsnNode[] before, InsnList code) {
        // Any original instruction other than these six must remain in order,
        // including labels, branches, finally handlers, query calls and frames.
        var removed = Arrays.stream(before).filter(i -> !code.contains(i)).toList();
        Audit.require(removed.size() == 6 && code.size() == before.length-2,"edit count");
        Audit.require(removed.get(0) instanceof TypeInsnNode t && t.getOpcode() == NEW && t.desc.equals(ARRAY)
                && removed.get(1).getOpcode() == DUP
                && call(removed.get(2),INVOKESPECIAL,ARRAY,"<init>","()V")
                && call(removed.get(3),INVOKEINTERFACE,"java/util/List","add","(Ljava/lang/Object;)Z")
                && removed.get(4).getOpcode() == POP
                && call(removed.get(5),INVOKEINTERFACE,"java/util/List","iterator","()Ljava/util/Iterator;"),
                "unexpected removed instruction");
        int index = 0, list = -1;
        for (var old : before) {
            int edit = removed.indexOf(old);
            if (edit == 1 || edit == 2) continue;
            var now = code.get(index++);
            switch (edit) {
                case -1 -> Audit.require(old == now,"reordered instruction");
                case 0 -> {
                    Audit.require(now.getOpcode() == ACONST_NULL,"null initialization");
                    var store = now.getNext();
                    while (store != null && store.getOpcode() < 0) store = store.getNext();
                    Audit.require(store instanceof VarInsnNode && store.getOpcode() == ASTORE,"pending slot");
                    list = ((VarInsnNode)store).var;
                }
                case 3 -> Audit.require(call(now,INVOKESTATIC,HELPER,"add",
                        "(Ljava/util/List;Ljava/lang/Object;)L" + ARRAY + ";"),"lazy add");
                case 4 -> Audit.require(now instanceof VarInsnNode v && v.getOpcode() == ASTORE && v.var == list,
                        "write back to original slot");
                case 5 -> Audit.require(call(now,INVOKESTATIC,HELPER,"iterator",
                        "(Ljava/util/List;)Ljava/util/Iterator;"),"lazy iterator");
                default -> throw new IllegalStateException("unknown edit");
            }
        }
        Audit.require(index == code.size(),"extra instructions");
    }

    private void check(byte[] bytes, int mode, int flags) throws Exception {
        var level = new ClassNode();
        new ClassReader(bytes).accept(level,flags);
        if (mode != 0) {
            Audit.require(shape.invoke(null,level,names).equals(1),"shape hook");
            loop.invoke(loops,level,mode == 1);
        }
        String state = "L" + names.getProperty("BlockState") + ";";
        String desc = "(L" + names.getProperty("BlockPos") + ";" + state + state + "I)V";
        String name = names.getProperty("ServerLevel.sendBlockUpdated","sendBlockUpdated");
        var method = level.methods.stream().filter(m -> m.name.equals(name) && m.desc.equals(desc))
                .findFirst().orElseThrow();
        new Analyzer<>(new BasicVerifier()).analyze(level.name,method);
        var before = method.instructions.toArray();
        var handlers = method.tryCatchBlocks.toArray();
        int locals = method.maxLocals, stack = method.maxStack;
        Audit.require(pending.invoke(null,level,names).equals(3),"pending hook count");
        Audit.require(Arrays.equals(handlers,method.tryCatchBlocks.toArray()) && locals == method.maxLocals
                && stack == method.maxStack,"changed exception table or frame capacity");
        edits(before,method.instructions);
        new Analyzer<>(new BasicVerifier()).analyze(level.name,method);
        try {
            pending.invoke(null,level,names);
            throw new IllegalStateException("accepted repeated installation");
        } catch (InvocationTargetException e) {
            if (!(e.getCause() instanceof IllegalStateException)) throw e;
        }
    }

    private String run(String target, Path mod) throws Exception {
        var bytes = server(target);
        int[] verified = new int[3];
        for (int mode = 0; mode < verified.length; mode++) {
            for (int flags : List.of(ClassReader.SKIP_DEBUG,ClassReader.EXPAND_FRAMES)) {
                check(bytes,mode,flags);
                verified[mode]++;
            }
        }
        int count = Arrays.stream(verified).sum();
        var sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(mod)));
        return String.join(",",target,sha,""+verified[0],""+verified[1],""+verified[2],
                ""+count,""+(2*count),""+count);
    }

    public static void main(String[] args) throws Exception {
        Path output = Path.of(args.length > 0 ? args[0] : "build/pending-check.csv");
        String version = args.length > 1 ? args[1] : "0.6.0";
        var rows = new ArrayList<String>();
        rows.add("target,sha256,original,fast,measured,editChecks,stackChecks,repeatedInstallsRejected");
        for (var mc : List.of("1.20.1","1.21.1","26.1.2","26.4.1","26.4")) {
            for (var platform : List.of(mc.equals("1.20.1") ? "forge" : "neoforge","fabric")) {
                String target = platform + "-" + mc;
                Path mod = Path.of("build/libs/fastpathfindingupdates-" + target + "-" + version + ".jar");
                try (var loader = new URLClassLoader(new URL[]{mod.toUri().toURL()},PendingCheck.class.getClassLoader())) {
                    rows.add(new PendingCheck(loader,target).run(target,mod));
                    System.out.println(rows.getLast());
                }
            }
        }
        Files.createDirectories(output.toAbsolutePath().getParent());
        Files.write(output,rows);
    }
}
