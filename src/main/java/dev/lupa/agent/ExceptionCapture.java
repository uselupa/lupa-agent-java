package dev.lupa.agent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Wraps a method in a catch-all handler that reports the method's variables to
 * {@link LupaRuntime#thrown} and then rethrows the same exception. The handler comes last in the
 * exception table, so the method's own catch blocks still run first and only exceptions that
 * leave the method are reported.
 *
 * <p>A variable can be read in the handler only if its slot holds one kind of value for the whole
 * method. Such slots are given a default value on entry so that they are always assigned; slots
 * the compiler reuses for different kinds of values are left out.
 */
final class ExceptionCapture {

    static final String THROWN_DESCRIPTOR =
            "(Ljava/lang/Throwable;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)V";

    private static final int MAX_VARIABLES = 40;
    private static final char SECOND_HALF = '2'; // upper half of a long or double

    private ExceptionCapture() {
    }

    /** Returns false if the method has no code to wrap (abstract, native, bridge, static initializer). */
    static boolean wrap(String className, MethodNode method, List<FieldNode> capturedFields) {
        int skipped = Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE | Opcodes.ACC_BRIDGE;
        if ((method.access & skipped) != 0 || "<clinit>".equals(method.name) || method.instructions.size() == 0) {
            return false;
        }
        InsnList instructions = method.instructions;

        // A constructor may not touch "this" until the super (or this) constructor has returned, so
        // its guarded range starts right after that call. Calls on objects it creates itself are skipped.
        AbstractInsnNode afterSuper = null;
        if ("<init>".equals(method.name)) {
            int created = 0;
            int superCalls = 0;
            for (AbstractInsnNode node = instructions.getFirst(); node != null; node = node.getNext()) {
                if (node.getOpcode() == Opcodes.NEW) {
                    created++;
                } else if (node.getOpcode() == Opcodes.INVOKESPECIAL && "<init>".equals(((MethodInsnNode) node).name)) {
                    if (created == 0) {
                        superCalls++;
                        if (afterSuper == null) {
                            afterSuper = node;
                        }
                    } else {
                        created--;
                    }
                }
            }
            // Some compilers (Groovy, for one) choose between several super constructors at run time.
            // There is then no single point after which "this" is usable, so such a constructor is left alone.
            if (superCalls != 1) {
                return false;
            }
        }

        // 1. Which kind of value does each slot hold?
        Map<Integer, Character> kinds = new HashMap<>();
        Set<Integer> mixed = new HashSet<>();
        int slot = 0;
        if ((method.access & Opcodes.ACC_STATIC) == 0) {
            mark(kinds, mixed, slot++, 'A');
        }
        for (Type argument : Type.getArgumentTypes(method.desc)) {
            mark(kinds, mixed, slot, kind(argument));
            if (argument.getSize() == 2) {
                mark(kinds, mixed, slot + 1, SECOND_HALF);
            }
            slot += argument.getSize();
        }
        int firstLocal = slot;
        List<int[]> lines = new ArrayList<>(); // {instruction index, line}
        for (AbstractInsnNode node = instructions.getFirst(); node != null; node = node.getNext()) {
            int opcode = node.getOpcode();
            if (node instanceof VarInsnNode && opcode >= Opcodes.ISTORE && opcode <= Opcodes.ASTORE) {
                char kind = "IJFDA".charAt(opcode - Opcodes.ISTORE);
                int index = ((VarInsnNode) node).var;
                mark(kinds, mixed, index, kind);
                if (kind == 'J' || kind == 'D') {
                    mark(kinds, mixed, index + 1, SECOND_HALF);
                }
            } else if (node instanceof IincInsnNode) {
                mark(kinds, mixed, ((IincInsnNode) node).var, 'I');
            } else if (node instanceof LineNumberNode) {
                lines.add(new int[] {instructions.indexOf(node), ((LineNumberNode) node).line});
            }
        }

        // 2. Pick the named variables that can be read safely, with the lines on which each is alive.
        List<LocalVariableNode> captured = new ArrayList<>();
        StringBuilder meta = new StringBuilder();
        Map<Integer, Character> toInitialize = new TreeMap<>();
        if (method.localVariables != null) {
            for (LocalVariableNode local : method.localVariables) {
                char kind = kind(Type.getType(local.desc));
                if (captured.size() == MAX_VARIABLES || ProbeTransformer.madeByCompiler(local.name)
                        || !readable(kinds, mixed, local.index, kind)) {
                    continue;
                }
                int[] range = lineRange(lines, instructions.indexOf(local.start), instructions.indexOf(local.end));
                if (meta.length() > 0) {
                    meta.append(';');
                }
                meta.append(local.name).append('|').append(range[0]).append('|').append(range[1]);
                captured.add(local);
                if (local.index >= firstLocal) {
                    toInitialize.put(local.index, kind);
                }
            }
        }

        // Variables an anonymous or local class captured from the method around it are not locals of
        // this method: they are read from the synthetic fields that hold them, on "this". They are
        // alive for the whole method, and left out when a local of this method shadows the name.
        List<FieldNode> capturedVars = new ArrayList<>();
        if ((method.access & Opcodes.ACC_STATIC) == 0 && capturedFields != null) {
            Set<String> localNames = new HashSet<>();
            if (method.localVariables != null) {
                for (LocalVariableNode local : method.localVariables) {
                    localNames.add(local.name);
                }
            }
            for (FieldNode field : capturedFields) {
                String source = ValueFormatter.capturedName(field.name);
                if (source == null || localNames.contains(source)
                        || captured.size() + capturedVars.size() == MAX_VARIABLES) {
                    continue;
                }
                if (meta.length() > 0) {
                    meta.append(';');
                }
                meta.append(source).append("|0|0");
                capturedVars.add(field);
            }
        }

        // 3. Give those slots a value on entry, then open the guarded range.
        LabelNode start = new LabelNode();
        LabelNode end = new LabelNode();
        LabelNode handler = new LabelNode();
        LabelNode rethrow = new LabelNode();
        InsnList head = new InsnList();
        for (Map.Entry<Integer, Character> entry : toInitialize.entrySet()) {
            int position = "IJFDA".indexOf(entry.getValue());
            int[] defaults = {Opcodes.ICONST_0, Opcodes.LCONST_0, Opcodes.FCONST_0, Opcodes.DCONST_0, Opcodes.ACONST_NULL};
            head.add(new InsnNode(defaults[position]));
            head.add(new VarInsnNode(Opcodes.ISTORE + position, entry.getKey()));
        }
        if (afterSuper == null) {
            head.add(start);
            instructions.insert(head);
        } else {
            instructions.insert(afterSuper, start);
            instructions.insert(head);
        }

        // 4. The handler: report, then rethrow the very same exception.
        int exception = method.maxLocals;
        InsnList tail = new InsnList();
        tail.add(end);
        tail.add(handler);
        tail.add(new VarInsnNode(Opcodes.ASTORE, exception));
        // Out-of-memory and stack-overflow errors are passed on untouched: reporting needs memory and stack.
        tail.add(new VarInsnNode(Opcodes.ALOAD, exception));
        tail.add(new TypeInsnNode(Opcodes.INSTANCEOF, "java/lang/VirtualMachineError"));
        tail.add(new JumpInsnNode(Opcodes.IFNE, rethrow));
        tail.add(new VarInsnNode(Opcodes.ALOAD, exception));
        tail.add(new LdcInsnNode(className));
        tail.add(new LdcInsnNode(method.name));
        tail.add(new LdcInsnNode(meta.toString()));
        tail.add(ProbeTransformer.pushInt(captured.size() + capturedVars.size()));
        tail.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"));
        for (int i = 0; i < captured.size(); i++) {
            LocalVariableNode local = captured.get(i);
            Type type = Type.getType(local.desc);
            tail.add(new InsnNode(Opcodes.DUP));
            tail.add(ProbeTransformer.pushInt(i));
            tail.add(new VarInsnNode(type.getOpcode(Opcodes.ILOAD), local.index));
            ProbeTransformer.box(tail, type);
            tail.add(new InsnNode(Opcodes.AASTORE));
        }
        for (int i = 0; i < capturedVars.size(); i++) {
            FieldNode field = capturedVars.get(i);
            Type type = Type.getType(field.desc);
            tail.add(new InsnNode(Opcodes.DUP));
            tail.add(ProbeTransformer.pushInt(captured.size() + i));
            tail.add(new VarInsnNode(Opcodes.ALOAD, 0));
            tail.add(new FieldInsnNode(Opcodes.GETFIELD, className.replace('.', '/'), field.name, field.desc));
            ProbeTransformer.box(tail, type);
            tail.add(new InsnNode(Opcodes.AASTORE));
        }
        tail.add(new MethodInsnNode(Opcodes.INVOKESTATIC, ProbeTransformer.RUNTIME, "thrown", THROWN_DESCRIPTOR, false));
        tail.add(rethrow);
        tail.add(new VarInsnNode(Opcodes.ALOAD, exception));
        tail.add(new InsnNode(Opcodes.ATHROW));
        instructions.add(tail);

        method.tryCatchBlocks.add(new TryCatchBlockNode(start, end, handler, null));
        return true;
    }

    private static void mark(Map<Integer, Character> kinds, Set<Integer> mixed, int slot, char kind) {
        Character known = kinds.putIfAbsent(slot, kind);
        if (known != null && known != kind) {
            mixed.add(slot);
        }
    }

    private static boolean readable(Map<Integer, Character> kinds, Set<Integer> mixed, int slot, char kind) {
        if (mixed.contains(slot) || !Character.valueOf(kind).equals(kinds.get(slot))) {
            return false;
        }
        if (kind == 'J' || kind == 'D') {
            return !mixed.contains(slot + 1) && Character.valueOf(SECOND_HALF).equals(kinds.get(slot + 1));
        }
        return true;
    }

    private static char kind(Type type) {
        switch (type.getSort()) {
            case Type.BOOLEAN: case Type.BYTE: case Type.CHAR: case Type.SHORT: case Type.INT: return 'I';
            case Type.LONG: return 'J';
            case Type.FLOAT: return 'F';
            case Type.DOUBLE: return 'D';
            default: return 'A';
        }
    }

    /**
     * First and last source line on which a variable is alive, or {0, 0} when the class has no line
     * numbers. A variable whose whole life is on one line gets the line that was current at its start.
     */
    private static int[] lineRange(List<int[]> lines, int from, int to) {
        int first = 0;
        int last = 0;
        int before = 0;
        for (int[] line : lines) {
            if (line[0] < from) {
                before = line[1];
            } else if (line[0] < to) {
                first = first == 0 ? line[1] : Math.min(first, line[1]);
                last = Math.max(last, line[1]);
            }
        }
        return first == 0 ? new int[] {before, before} : new int[] {first, last};
    }
}
