package dev.lupa.agent;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Tells the calls of a watched block apart. Each method the block covers gets one more variable, filled at its start
 * by {@link LupaRuntime#enter}. Every call has its own copy of it, whatever thread it runs on and however deep it calls
 * itself, and nothing has to be cleaned up when the call ends.
 */
final class BlockCalls {

    private final ClassNode classNode;
    private final Probe probe;
    private final Map<MethodNode, Integer> variables = new IdentityHashMap<>();

    BlockCalls(ClassNode classNode, Probe probe) {
        this.classNode = classNode;
        this.probe = probe;
    }

    /** The number of the variable that holds the call, or -1 for a method whose calls cannot be told apart this way. */
    int variable(MethodNode method) {
        if (continuesLater(method)) {
            return -1;
        }
        return variables.computeIfAbsent(method, added -> added.maxLocals++);
    }

    /**
     * Whether the block begins anew each time this line is passed: when it is the first line of a block that is only a
     * part of the method, such as the body of a loop. A block with the whole method in it begins when the method does.
     */
    boolean begins(MethodNode method, int line) {
        int[] range = LineEntries.range(method);
        return range != null && range[0] < probe.line && line == firstLineInBlock(method) && enclosing(method) == null;
    }

    void insertEntries() {
        for (Map.Entry<MethodNode, Integer> entry : variables.entrySet()) {
            MethodNode method = entry.getKey();
            int variable = entry.getValue();
            String place = place(method);
            InsnList code = new InsnList();
            code.add(place == null ? new InsnNode(Opcodes.ACONST_NULL) : new LdcInsnNode(place));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, ProbeTransformer.RUNTIME, "enter", "(Ljava/lang/String;)Ljava/lang/Object;", false));
            code.add(new VarInsnNode(Opcodes.ASTORE, variable));
            method.instructions.insert(code);
            for (AbstractInsnNode node = method.instructions.getFirst(); node != null; node = node.getNext()) {
                if (node instanceof FrameNode) {
                    declare((FrameNode) node, variable);
                }
            }
        }
    }

    /** Adds the variable to a frame that was read in full. The numbers in between are not in use there. */
    private static void declare(FrameNode frame, int variable) {
        List<Object> locals = new ArrayList<>(frame.local);
        int used = 0;
        for (Object local : locals) {
            used += local == Opcodes.LONG || local == Opcodes.DOUBLE ? 2 : 1;
        }
        for (; used < variable; used++) {
            locals.add(Opcodes.TOP);
        }
        locals.add("java/lang/Object");
        frame.local = locals;
    }

    private String place(MethodNode method) {
        String outer = enclosing(method);
        if (outer != null) {
            return ">" + probe.id + "@" + outer;
        }
        for (MethodNode other : variables.keySet()) {
            if (method.name.equals(enclosing(other))) {
                return probe.id + "@" + method.name;
            }
        }
        return null;
    }

    /** For the body of a lambda: the method it is written in, if the block covers lines of that method too. Else null. */
    private String enclosing(MethodNode lambda) {
        String name = enclosingName(lambda.name);
        if (name != null) {
            for (MethodNode method : classNode.methods) {
                if (method.name.equals(name) && firstLineInBlock(method) > 0 && !continuesLater(method)) {
                    return name;
                }
            }
        }
        return null;
    }

    /** javac calls the body of a lambda "lambda$handle$0"; Kotlin calls it "handle$lambda$0". */
    static String enclosingName(String method) {
        if (method.startsWith("lambda$")) {
            int end = method.lastIndexOf('$');
            String name = end > 7 ? method.substring(7, end) : "";
            return name.equals("new") ? "<init>" : name.equals("static") ? "<clinit>" : name.isEmpty() ? null : name;
        }
        int at = method.indexOf("$lambda$");
        return at > 0 ? method.substring(0, at) : null;
    }

    /**
     * A Kotlin suspend function is left and entered again each time it waits, so one call of it is many calls for the JVM.
     * Its captures carry no number.
     */
    private static boolean continuesLater(MethodNode method) {
        return method.name.equals("invokeSuspend") || method.desc.contains("Lkotlin/coroutines/Continuation;)");
    }

    private int firstLineInBlock(MethodNode method) {
        int first = 0;
        for (AbstractInsnNode node = method.instructions.getFirst(); node != null; node = node.getNext()) {
            if (node instanceof LineNumberNode) {
                int line = ((LineNumberNode) node).line;
                if (line >= probe.line && line <= probe.endLine && (first == 0 || line < first)) {
                    first = line;
                }
            }
        }
        return first;
    }
}
