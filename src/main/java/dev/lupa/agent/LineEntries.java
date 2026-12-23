package dev.lupa.agent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;

/**
 * Finds the places in a method where a source line begins to run.
 *
 * <p>One line can have several entries in the line table, for two different reasons. A statement that spans
 * lines, or the head of a for loop, comes back to its first line: that is still one run of the line, and it
 * must report once. The body of a finally block is copied to every way out of the try: normally, after a
 * caught exception and after one that nobody catches. Those are different runs, and each copy must report.
 *
 * <p>The difference is in how the entries are reached. An entry that can only be reached through one that
 * already reports is a return to the same line. An entry that can be reached without it is a copy.
 */
final class LineEntries {

    private LineEntries() {
    }

    /** The instructions in front of which the line reports, in the order of the code. Empty if the line is not in this method. */
    static List<AbstractInsnNode> of(MethodNode method, int line) {
        List<Integer> markers = new ArrayList<>();
        InsnList code = method.instructions;
        for (int i = 0; i < code.size(); i++) {
            AbstractInsnNode node = code.get(i);
            if (node instanceof LineNumberNode && ((LineNumberNode) node).line == line) {
                markers.add(i);
            }
        }
        List<AbstractInsnNode> places = new ArrayList<>();
        Set<Integer> reporting = new HashSet<>();
        for (int marker : markers) {
            // A stack map frame may sit between the line marker and the first instruction of the line. It has
            // to stay attached to the jump target, so skip ahead to the first real instruction.
            AbstractInsnNode first = code.get(marker).getNext();
            while (first != null && first.getOpcode() == -1) {
                first = first.getNext();
            }
            if (first == null || places.contains(first)) {
                continue;
            }
            if (reporting.isEmpty() || reachedWithout(method, marker, reporting)) {
                places.add(first);
                reporting.add(marker);
            }
        }
        return places;
    }

    /** The first and the last source line of a method, or null if it has no line numbers. */
    static int[] range(MethodNode method) {
        int first = 0;
        int last = 0;
        for (AbstractInsnNode node = method.instructions.getFirst(); node != null; node = node.getNext()) {
            if (node instanceof LineNumberNode) {
                int line = ((LineNumberNode) node).line;
                first = first == 0 ? line : Math.min(first, line);
                last = Math.max(last, line);
            }
        }
        return first == 0 ? null : new int[] {first, last};
    }

    /** Whether the method can get from its start to {@code target} without passing one of the {@code closed} positions. */
    private static boolean reachedWithout(MethodNode method, int target, Set<Integer> closed) {
        InsnList code = method.instructions;
        boolean[] seen = new boolean[code.size()];
        Deque<Integer> open = new ArrayDeque<>();
        open.add(0);
        while (!open.isEmpty()) {
            int at = open.remove();
            if (at >= seen.length || seen[at] || closed.contains(at)) {
                continue;
            }
            if (at == target) {
                return true;
            }
            seen[at] = true;
            for (LabelNode next : jumps(code.get(at))) {
                open.add(code.indexOf(next));
            }
            if (fallsThrough(code.get(at))) {
                open.add(at + 1);
            }
            for (TryCatchBlockNode block : method.tryCatchBlocks) {
                if (code.indexOf(block.start) <= at && at < code.indexOf(block.end)) {
                    open.add(code.indexOf(block.handler));
                }
            }
        }
        return false;
    }

    private static List<LabelNode> jumps(AbstractInsnNode node) {
        List<LabelNode> targets = new ArrayList<>();
        if (node instanceof JumpInsnNode) {
            targets.add(((JumpInsnNode) node).label);
        } else if (node instanceof TableSwitchInsnNode) {
            targets.add(((TableSwitchInsnNode) node).dflt);
            targets.addAll(((TableSwitchInsnNode) node).labels);
        } else if (node instanceof LookupSwitchInsnNode) {
            targets.add(((LookupSwitchInsnNode) node).dflt);
            targets.addAll(((LookupSwitchInsnNode) node).labels);
        } else {
            return Collections.emptyList();
        }
        return targets;
    }

    private static boolean fallsThrough(AbstractInsnNode node) {
        int opcode = node.getOpcode();
        return opcode != Opcodes.GOTO && opcode != Opcodes.ATHROW && opcode != Opcodes.TABLESWITCH && opcode != Opcodes.LOOKUPSWITCH
                && opcode != Opcodes.RET && !(opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN);
    }
}
