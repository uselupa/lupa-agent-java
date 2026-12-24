package dev.lupa.agent;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.CRC32;

import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * A short text that stands for the code of some methods and the lines it is on. The server compares it between the
 * instances of an application: when it differs, a line number means other code there. Names with a "$" are left out,
 * because compilers and other agents make them up anew each time.
 */
final class CodeMark {

    private CodeMark() {
    }

    static String of(List<MethodNode> methods) {
        CRC32 sum = new CRC32();
        for (MethodNode method : methods) {
            add(sum, method.name);
            add(sum, method.desc);
            if (method.localVariables != null) {
                for (LocalVariableNode variable : method.localVariables) {
                    add(sum, variable.name);
                }
            }
            for (AbstractInsnNode node = method.instructions.getFirst(); node != null; node = node.getNext()) {
                if (node instanceof LineNumberNode) {
                    add(sum, ":" + ((LineNumberNode) node).line);
                } else if (node instanceof MethodInsnNode) {
                    add(sum, ((MethodInsnNode) node).name);
                } else if (node instanceof FieldInsnNode) {
                    add(sum, ((FieldInsnNode) node).name);
                } else if (node instanceof LdcInsnNode) {
                    add(sum, String.valueOf(((LdcInsnNode) node).cst));
                } else if (node.getOpcode() >= 0 && !(node instanceof VarInsnNode)) {
                    sum.update(node.getOpcode());
                }
            }
        }
        return methods.isEmpty() ? "" : "java:" + Long.toHexString(sum.getValue());
    }

    private static void add(CRC32 sum, String text) {
        if (text.indexOf('$') < 0 || text.startsWith("lambda$")) {
            sum.update(text.getBytes(StandardCharsets.UTF_8));
            sum.update(0);
        }
    }
}
