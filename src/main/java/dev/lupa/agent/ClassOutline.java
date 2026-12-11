package dev.lupa.agent;

import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodNode;

import dev.lupa.protocol.Json;

/**
 * Describes a loaded class for people who want to pick a method instead of typing a line number:
 * each method's name, its parameters and the lines it covers. Read from the class file; nothing is run.
 */
final class ClassOutline {

    private ClassOutline() {
    }

    static Map<String, Object> of(Instrumentation instrumentation, String className) {
        Map<String, Object> outline = Json.object("class", className);
        try {
            Class<?> found = null;
            for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
                if (loaded.getName().equals(className) && loaded.getClassLoader() != null) {
                    found = loaded;
                    break;
                }
            }
            if (found == null) {
                outline.put("error", "this class is not loaded in the application right now");
                return outline;
            }
            ClassNode node = new ClassNode();
            try (InputStream in = found.getClassLoader().getResourceAsStream(className.replace('.', '/') + ".class")) {
                if (in == null) {
                    outline.put("error", "the class file cannot be read");
                    return outline;
                }
                new ClassReader(in).accept(node, ClassReader.SKIP_FRAMES);
            }
            List<Object> methods = new ArrayList<>();
            for (MethodNode method : node.methods) {
                int hidden = Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE;
                if ((method.access & hidden) != 0 || "<clinit>".equals(method.name) || methods.size() == 200) {
                    continue;
                }
                int first = 0;
                int last = 0;
                for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof LineNumberNode) {
                        int line = ((LineNumberNode) insn).line;
                        first = first == 0 ? line : Math.min(first, line);
                        last = Math.max(last, line);
                    }
                }
                if (first == 0) {
                    continue; // no line numbers: nothing to point at
                }
                Type[] types = Type.getArgumentTypes(method.desc);
                String[] names = new String[types.length];
                int slot = (method.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
                for (int i = 0; i < types.length; i++) {
                    names[i] = simple(types[i].getClassName());
                    if (method.localVariables != null) {
                        for (LocalVariableNode local : method.localVariables) {
                            if (local.index == slot) {
                                names[i] = local.name;
                                break;
                            }
                        }
                    }
                    slot += types[i].getSize();
                }
                methods.add(Json.object("name", "<init>".equals(method.name) ? "new " + simple(className) : method.name,
                        "params", List.of(names), "line", first, "end", last));
            }
            outline.put("methods", methods);
        } catch (Throwable failure) {
            outline.put("error", "the class could not be described: " + failure);
        }
        return outline;
    }

    private static String simple(String name) {
        int cut = Math.max(name.lastIndexOf('.'), name.lastIndexOf('$'));
        return cut < 0 ? name : name.substring(cut + 1);
    }
}
