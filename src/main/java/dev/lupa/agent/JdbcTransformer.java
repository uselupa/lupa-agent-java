package dev.lupa.agent;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.Set;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Makes JDBC statements report each call to {@link JdbcHook}. A class is changed when it implements the
 * JDBC interfaces itself, which is the case for every driver and for the wrappers connection pools generate;
 * a class that only extends one is covered by the method it inherits. Applied through a retransform, like probes,
 * so the JVM verifies it and keeps the original class if the new code is rejected.
 */
final class JdbcTransformer implements ClassFileTransformer {

    private static final String HOOK = "dev/lupa/agent/JdbcHook";
    private static final Set<String> STATEMENTS = Set.of("java/sql/Statement", "java/sql/PreparedStatement", "java/sql/CallableStatement");
    private static final Set<String> RUN = Set.of("execute", "executeQuery", "executeUpdate", "executeLargeUpdate", "executeBatch", "executeLargeBatch");
    private static boolean installed;

    static synchronized void install(Instrumentation instrumentation) {
        if (installed || instrumentation == null) {
            return;
        }
        installed = true;
        instrumentation.addTransformer(new JdbcTransformer(), true);
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            try {
                if (!loaded.isInterface() && !loaded.isArray() && instrumentation.isModifiableClass(loaded) && implementsJdbc(loaded)) {
                    instrumentation.retransformClasses(loaded);
                }
            } catch (Throwable ignored) {
                // a class that cannot be watched stays as it is
            }
        }
    }

    private static boolean implementsJdbc(Class<?> type) {
        for (Class<?> declared : type.getInterfaces()) {
            String name = declared.getName().replace('.', '/');
            if (STATEMENTS.contains(name) || "java/sql/Connection".equals(name)) {
                return true;
            }
        }
        return false;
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
            boolean statement = false;
            boolean connection = false;
            for (String declared : reader.getInterfaces()) {
                statement |= STATEMENTS.contains(declared);
                connection |= "java/sql/Connection".equals(declared);
            }
            if (!statement && !connection) {
                return null;
            }
            if (classBeingRedefined == null) {
                // First load: leave the class alone and come back with a retransform, which the JVM verifies.
                LupaRuntime.retransformLater(internalName.replace('/', '.'));
                return null;
            }
            ClassNode classNode = new ClassNode();
            reader.accept(classNode, 0);
            boolean changed = false;
            for (MethodNode method : classNode.methods) {
                if ((method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE | Opcodes.ACC_STATIC)) != 0 || "<init>".equals(method.name)) {
                    continue;
                }
                if (statement && RUN.contains(method.name)) {
                    runs(method);
                    changed = true;
                } else if (connection && ("prepareStatement".equals(method.name) || "prepareCall".equals(method.name)) && method.desc.startsWith("(Ljava/lang/String;")) {
                    prepares(method);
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
            System.err.println("[lupa] could not watch database calls in " + internalName + ": " + failure);
            return null;
        }
    }

    /** Reports the SQL a prepared statement was made from, on every return. */
    private static void prepares(MethodNode method) {
        InsnList code = method.instructions;
        for (AbstractInsnNode node = code.getFirst(); node != null; node = node.getNext()) {
            if (node.getOpcode() == Opcodes.ARETURN) {
                InsnList report = new InsnList();
                report.add(new InsnNode(Opcodes.DUP));
                report.add(new VarInsnNode(Opcodes.ALOAD, 1));
                report.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "prepared", "(Ljava/lang/Object;Ljava/lang/Object;)V", false));
                code.insertBefore(node, report);
            }
        }
    }

    /** A call at the start, one before every return, and a handler that reports the exception and throws it again. */
    private static void runs(MethodNode method) {
        LabelNode start = new LabelNode();
        LabelNode end = new LabelNode();
        LabelNode handler = new LabelNode();
        InsnList code = method.instructions;
        boolean counts = "executeUpdate".equals(method.name) || "executeLargeUpdate".equals(method.name);
        for (AbstractInsnNode node = code.getFirst(); node != null; node = node.getNext()) {
            int opcode = node.getOpcode();
            if (opcode == Opcodes.IRETURN || opcode == Opcodes.LRETURN || opcode == Opcodes.ARETURN || opcode == Opcodes.RETURN) {
                InsnList report = new InsnList();
                if (counts && opcode == Opcodes.IRETURN) {
                    report.add(new InsnNode(Opcodes.DUP));
                    report.add(new InsnNode(Opcodes.I2L));
                    report.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "exitCount", "(J)V", false));
                } else if (counts && opcode == Opcodes.LRETURN) {
                    report.add(new InsnNode(Opcodes.DUP2));
                    report.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "exitCount", "(J)V", false));
                } else {
                    report.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "exit", "()V", false));
                }
                code.insertBefore(node, report);
            }
        }
        InsnList enter = new InsnList();
        enter.add(new VarInsnNode(Opcodes.ALOAD, 0));
        if (method.desc.startsWith("(Ljava/lang/String;")) {
            enter.add(new VarInsnNode(Opcodes.ALOAD, 1));
        } else {
            enter.add(new InsnNode(Opcodes.ACONST_NULL));
        }
        enter.add(new LdcInsnNode(method.name.startsWith("executeQuery") ? "query" : method.name.contains("Update") ? "update" : method.name.contains("Batch") ? "batch" : "execute"));
        enter.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "enter", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;)V", false));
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
