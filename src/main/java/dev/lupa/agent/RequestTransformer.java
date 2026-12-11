package dev.lupa.agent;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Makes the servlet entry point report every request to {@link RequestHook}. The change is made to
 * {@code HttpServlet.service(ServletRequest, ServletResponse)}, which every servlet container calls
 * once per request, in both the javax and the jakarta flavour. Like probes, it is applied through a
 * retransform, so the JVM verifies it and keeps the original class if the new code is rejected.
 */
final class RequestTransformer implements ClassFileTransformer {

    private static final String[] SERVLETS = {"javax/servlet/http/HttpServlet", "jakarta/servlet/http/HttpServlet"};
    private static final String HOOK = "dev/lupa/agent/RequestHook";
    private static boolean installed;

    /** Starts watching for the servlet class, now if it is already loaded. */
    static synchronized void install(Instrumentation instrumentation) {
        if (installed || instrumentation == null) {
            return;
        }
        installed = true;
        instrumentation.addTransformer(new RequestTransformer(), true);
        for (String name : SERVLETS) {
            String dotted = name.replace('/', '.');
            for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
                if (loaded.getName().equals(dotted) && instrumentation.isModifiableClass(loaded)) {
                    try {
                        instrumentation.retransformClasses(loaded);
                    } catch (Throwable rejected) {
                        System.err.println("[lupa] could not watch requests in " + dotted + ": " + rejected);
                    }
                }
            }
        }
    }

    @Override
    public byte[] transform(ClassLoader loader, String internalName, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (internalName == null) {
            return null;
        }
        boolean servlet = false;
        for (String name : SERVLETS) {
            servlet |= name.equals(internalName);
        }
        if (!servlet) {
            return null;
        }
        if (classBeingRedefined == null) {
            // First load: leave the class alone and come back with a retransform, which the JVM verifies.
            LupaRuntime.retransformLater(internalName.replace('/', '.'));
            return null;
        }
        try {
            ClassNode classNode = new ClassNode();
            new ClassReader(classfileBuffer).accept(classNode, 0);
            String flavour = internalName.startsWith("jakarta") ? "jakarta" : "javax";
            String wanted = "(L" + flavour + "/servlet/ServletRequest;L" + flavour + "/servlet/ServletResponse;)V";
            boolean changed = false;
            for (MethodNode method : classNode.methods) {
                if ("service".equals(method.name) && wanted.equals(method.desc) && (method.access & Opcodes.ACC_ABSTRACT) == 0) {
                    wrap(method);
                    changed = true;
                }
            }
            if (!changed) {
                return null;
            }
            org.objectweb.asm.ClassWriter writer = new HierarchyWriter(loader, classNode.name, classNode.superName,
                    (classNode.access & Opcodes.ACC_INTERFACE) != 0);
            classNode.accept(writer);
            return writer.toByteArray();
        } catch (Throwable failure) {
            // Never let an instrumentation problem break the host application: keep the original class.
            System.err.println("[lupa] could not watch requests in " + internalName + ": " + failure);
            return null;
        }
    }

    /**
     * Adds a call at the start, a call before every return, and a handler that reports the exception
     * and throws it again. Arguments: 1 is the request, 2 is the response.
     */
    private static void wrap(MethodNode method) {
        LabelNode start = new LabelNode();
        LabelNode end = new LabelNode();
        LabelNode handler = new LabelNode();
        InsnList code = method.instructions;

        for (AbstractInsnNode node = code.getFirst(); node != null; node = node.getNext()) {
            if (node.getOpcode() == Opcodes.RETURN) {
                InsnList report = new InsnList();
                report.add(new InsnNode(Opcodes.ACONST_NULL));
                report.add(new VarInsnNode(Opcodes.ALOAD, 1));
                report.add(new VarInsnNode(Opcodes.ALOAD, 2));
                report.add(exit());
                code.insertBefore(node, report);
            }
        }

        InsnList enter = new InsnList();
        enter.add(new VarInsnNode(Opcodes.ALOAD, 1));
        enter.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "enter", "(Ljava/lang/Object;)V", false));
        enter.add(start);
        code.insert(enter);

        code.add(end);
        code.add(handler);
        code.add(new InsnNode(Opcodes.DUP));
        code.add(new VarInsnNode(Opcodes.ALOAD, 1));
        code.add(new VarInsnNode(Opcodes.ALOAD, 2));
        code.add(exit());
        code.add(new InsnNode(Opcodes.ATHROW));
        // After the handlers the method already had, so that its own try blocks still come first.
        method.tryCatchBlocks.add(new TryCatchBlockNode(start, end, handler, "java/lang/Throwable"));
    }

    private static MethodInsnNode exit() {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "exit",
                "(Ljava/lang/Throwable;Ljava/lang/Object;Ljava/lang/Object;)V", false);
    }
}
