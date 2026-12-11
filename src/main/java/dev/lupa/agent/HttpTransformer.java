package dev.lupa.agent;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.Map;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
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
 * Makes the common HTTP clients report each call to {@link HttpHook}: Spring's RestTemplate, Apache HttpClient 4 and 5
 * (the classes that extend CloseableHttpClient) and OkHttp's RealCall. Applied through a retransform, like JDBC.
 * The JDK's own java.net.http client is not covered.
 */
final class HttpTransformer implements ClassFileTransformer {

    private static final String HOOK = "dev/lupa/agent/HttpHook";
    /** class (or super class) -> the method that makes the call */
    private static final Map<String, String> TARGETS = Map.of(
            "org/springframework/web/client/RestTemplate", "doExecute",
            "org/apache/http/impl/client/CloseableHttpClient", "doExecute",
            "org/apache/hc/client5/http/impl/classic/CloseableHttpClient", "doExecute",
            "okhttp3/internal/connection/RealCall", "execute");
    private static boolean installed;

    static synchronized void install(Instrumentation instrumentation) {
        if (installed || instrumentation == null) {
            return;
        }
        installed = true;
        instrumentation.addTransformer(new HttpTransformer(), true);
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            try {
                if (!loaded.isInterface() && !loaded.isArray() && instrumentation.isModifiableClass(loaded) && matches(loaded)) {
                    instrumentation.retransformClasses(loaded);
                }
            } catch (Throwable ignored) {
                // a class that cannot be watched stays as it is
            }
        }
    }

    private static boolean matches(Class<?> type) {
        String name = type.getName().replace('.', '/');
        Class<?> parent = type.getSuperclass();
        return TARGETS.containsKey(name) || (parent != null && TARGETS.containsKey(parent.getName().replace('.', '/')));
    }

    @Override
    public byte[] transform(ClassLoader loader, String internalName, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (internalName == null || internalName.startsWith("java/") || internalName.startsWith("jdk/") || internalName.startsWith("sun/")
                || internalName.startsWith("dev/lupa/") || internalName.startsWith("org/objectweb/asm/")) {
            return null;
        }
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            String method = TARGETS.get(internalName);
            if (method == null) {
                method = TARGETS.get(reader.getSuperName());
            }
            if (method == null) {
                return null;
            }
            if (classBeingRedefined == null) {
                LupaRuntime.retransformLater(internalName.replace('/', '.'));
                return null;
            }
            ClassNode classNode = new ClassNode();
            reader.accept(classNode, 0);
            boolean changed = false;
            for (MethodNode candidate : classNode.methods) {
                if (candidate.name.equals(method) && (candidate.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE | Opcodes.ACC_STATIC)) == 0
                        && candidate.instructions.size() > 0 && returnsObject(candidate)) {
                    wrap(candidate);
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
            System.err.println("[lupa] could not watch HTTP calls in " + internalName + ": " + failure);
            return null;
        }
    }

    private static boolean returnsObject(MethodNode method) {
        return Type.getReturnType(method.desc).getSort() == Type.OBJECT;
    }

    private static void wrap(MethodNode method) {
        LabelNode start = new LabelNode();
        LabelNode end = new LabelNode();
        LabelNode handler = new LabelNode();
        InsnList code = method.instructions;
        for (AbstractInsnNode node = code.getFirst(); node != null; node = node.getNext()) {
            if (node.getOpcode() == Opcodes.ARETURN) {
                InsnList report = new InsnList();
                report.add(new InsnNode(Opcodes.DUP));
                report.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "exitValue", "(Ljava/lang/Object;)V", false));
                code.insertBefore(node, report);
            }
        }
        InsnList enter = new InsnList();
        enter.add(new VarInsnNode(Opcodes.ALOAD, 0));
        Type[] arguments = Type.getArgumentTypes(method.desc);
        int slot = 1;
        for (int i = 0; i < 3; i++) {
            if (i < arguments.length && arguments[i].getSort() >= Type.ARRAY) {
                enter.add(new VarInsnNode(Opcodes.ALOAD, slot));
            } else {
                enter.add(new InsnNode(Opcodes.ACONST_NULL));
            }
            if (i < arguments.length) {
                slot += arguments[i].getSize();
            }
        }
        enter.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "enter",
                "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V", false));
        enter.add(start);
        code.insert(enter);
        code.add(end);
        code.add(handler);
        code.add(new InsnNode(Opcodes.DUP));
        code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "failed", "(Ljava/lang/Throwable;)V", false));
        code.add(new InsnNode(Opcodes.ATHROW));
        method.tryCatchBlocks.add(new TryCatchBlockNode(start, end, handler, "java/lang/Throwable"));
    }
}
