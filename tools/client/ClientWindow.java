import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/**
 * Only loaded by the isolated QuickPlay test JVM. Leave game and mod code
 * untouched, keep its GLFW window hidden and let the normal client shutdown
 * loop notice a close request. Never packaged in the production mod.
 */
public final class ClientWindow implements ClassFileTransformer {
    public static void premain(String ignored, Instrumentation instrumentation) {
        instrumentation.addTransformer(new ClientWindow());
    }

    @Override public byte[] transform(ClassLoader loader, String name, Class<?> old,
                                      ProtectionDomain domain, byte[] bytes) {
        if (!"org/lwjgl/glfw/GLFW".equals(name)) return null;
        var node = new ClassNode();
        new ClassReader(bytes).accept(node,0);
        int changed = 0;
        for (var method : node.methods) {
            if (method.name.equals("nglfwCreateWindow")) {
                var hide = new InsnList();
                hide.add(new LdcInsnNode(0x00020004)); // GLFW_VISIBLE
                hide.add(new InsnNode(ICONST_0));
                hide.add(new MethodInsnNode(INVOKESTATIC, name, "glfwWindowHint", "(II)V", false));
                method.instructions.insert(hide);
                changed++;
            }
            boolean closing = method.name.equals("glfwWindowShouldClose") && method.desc.equals("(J)Z");
            boolean showing = method.name.equals("glfwShowWindow") && method.desc.equals("(J)V");
            if (!closing && !showing) continue;
            method.instructions.clear();
            method.tryCatchBlocks.clear();
            if (method.localVariables != null) method.localVariables.clear();
            var mv = method;
            if (closing) {
                mv.visitTypeInsn(NEW,"java/io/File");
                mv.visitInsn(DUP);
                mv.visitLdcInsn("close.request");
                mv.visitMethodInsn(INVOKESPECIAL,"java/io/File","<init>","(Ljava/lang/String;)V",false);
                mv.visitMethodInsn(INVOKEVIRTUAL,"java/io/File","exists","()Z",false);
                mv.visitInsn(IRETURN);
            } else mv.visitInsn(RETURN);
            changed++;
        }
        if (changed != 3) throw new IllegalStateException("Unknown GLFW build");
        var out = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(out);
        System.out.println("[FPU-TEST] hidden window and normal close request enabled");
        return out.toByteArray();
    }
}
