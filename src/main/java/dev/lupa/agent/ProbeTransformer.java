package dev.lupa.agent;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.List;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.JSRInlinerAdapter;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Rewrites a class so that each requested line reports its local variables to {@link LupaRuntime},
 * and, for an exception probe, so that every method reports its variables when an exception leaves it.
 *
 * <p>Classes are only ever changed through a retransform, never while they are first loading: on a
 * retransform the JVM verifies the new bytecode and keeps the old one if it is rejected.
 */
final class ProbeTransformer implements ClassFileTransformer {

    static final String RUNTIME = "dev/lupa/agent/LupaRuntime";
    private static final String HIT_DESCRIPTOR = "(Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/Object;)V";
    private static final String HIT_IN_CALL_DESCRIPTOR = "(Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/Object;Ljava/lang/Object;)V";

    private final ProbeRegistry registry;

    ProbeTransformer(ProbeRegistry registry) {
        this.registry = registry;
    }

    @Override
    public byte[] transform(ClassLoader loader, String internalName, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (internalName == null || internalName.startsWith("dev/lupa/agent/")) {
            return null;
        }
        String className = internalName.replace('/', '.');
        List<Probe> probes = registry.activeFor(className);
        if (probes.isEmpty()) {
            return null; // returning null restores the original bytecode on retransform
        }
        if (classBeingRedefined == null) {
            // First load: leave the class alone and come back with a retransform, which the JVM verifies.
            LupaRuntime.retransformLater(className);
            return null;
        }
        try {
            ClassNode classNode = new ClassNode();
            // A block watch adds a variable to the methods it covers, and the frames have to say so: they are read in full.
            boolean block = probes.stream().anyMatch(probe -> probe.kind == Probe.Kind.LINE && probe.endLine > probe.line);
            new ClassReader(classfileBuffer).accept(classNode, block ? ClassReader.EXPAND_FRAMES : 0);

            for (Probe probe : probes) {
                if (probe.kind == Probe.Kind.LINE) { // before any of them has changed the code
                    probe.code = CodeMark.of(methodsWith(classNode, probe));
                }
            }
            boolean changed = false;
            boolean watched = false;
            boolean traced = false;
            for (Probe probe : probes) {
                if (probe.kind == Probe.Kind.EXCEPTION) {
                    watched = true;
                    continue;
                }
                if (probe.kind == Probe.Kind.TRACE) {
                    traced = true;
                    continue;
                }
                if (probe.endLine > probe.line) {
                    int lines = injectBlock(classNode, probe);
                    probe.status(lines > 0 ? Probe.Status.ACTIVE : Probe.Status.LINE_NOT_FOUND,
                            lines > 0 ? "watching " + lines + (lines == 1 ? " line" : " lines") + " of the block"
                                    : "no executable code on lines " + probe.line + " to " + probe.endLine);
                    changed |= lines > 0;
                    continue;
                }
                String problem = "no executable code on line " + probe.line + " or the " + NEARBY + " lines after it";
                boolean placed = false;
                // A blank line, a comment, a method's first line or the middle of a long statement has
                // no code of its own. The watch then goes on the next line that has.
                int line = lineWithCode(classNode, probe.line);
                for (MethodNode method : classNode.methods) {
                    if (line > 0 && inject(classNode, method, probe, line, null)) {
                        placed = true;
                        problem = method.localVariables == null || method.localVariables.isEmpty()
                                ? "class has no local variable names (compile with -g)"
                                : line == probe.line ? "" : "line " + probe.line + " has no code; watching line " + line;
                        break;
                    }
                }
                probe.status(placed ? Probe.Status.ACTIVE : Probe.Status.LINE_NOT_FOUND, problem);
                changed |= placed;
            }
            int wrapped = 0;
            if (watched) {
                boolean named = false;
                inlineSubroutines(classNode);
                for (MethodNode method : classNode.methods) {
                    if (ExceptionCapture.wrap(className, method, capturedFields(classNode))) {
                        wrapped++;
                        named |= method.localVariables != null && !method.localVariables.isEmpty();
                    }
                }
                for (Probe probe : probes) {
                    if (probe.kind != Probe.Kind.EXCEPTION) {
                        continue;
                    }
                    if (wrapped == 0) {
                        probe.status(Probe.Status.FAILED, "class has no methods with code");
                    } else {
                        probe.status(Probe.Status.ACTIVE, "watching " + wrapped + (wrapped == 1 ? " method" : " methods")
                                + (named ? "" : "; class has no local variable names (compile with -g)"));
                    }
                }
                changed |= wrapped > 0;
            }
            int timed = 0;
            if (traced) {
                inlineSubroutines(classNode);
                for (MethodNode method : classNode.methods) {
                    if (traceWrap(classNode.name.replace('/', '.'), method)) {
                        timed++;
                    }
                }
                for (Probe probe : probes) {
                    if (probe.kind == Probe.Kind.TRACE) {
                        probe.status(timed > 0 ? Probe.Status.ACTIVE : Probe.Status.FAILED, timed > 0 ? "tracing " + timed + " methods" : "no methods to trace");
                    }
                }
                changed |= timed > 0;
            }
            if (!changed) {
                return null;
            }
            // Line probes add no branches, so the existing frames stay valid. The exception handler
            // changes control flow, so the frames of a watched class are computed again.
            ClassWriter writer = wrapped > 0 || timed > 0
                    ? new HierarchyWriter(loader, classNode.name, classNode.superName,
                            (classNode.access & Opcodes.ACC_INTERFACE) != 0)
                    : new ClassWriter(ClassWriter.COMPUTE_MAXS);
            classNode.accept(writer);
            return writer.toByteArray();
        } catch (org.objectweb.asm.MethodTooLargeException full) {
            // Java allows 64 KB of code in one method. Only the newest watch gives way: the ones that fitted before stay.
            Probe newest = null;
            for (Probe probe : probes) {
                if (newest == null || (newest.settled() && !probe.settled())
                        || (newest.settled() == probe.settled() && probe.created > newest.created)) {
                    newest = probe;
                }
            }
            newest.status(Probe.Status.FAILED, "the method " + full.getMethodName() + " is too long to watch "
                    + (newest.kind == Probe.Kind.LINE && newest.endLine > newest.line ? "all these lines" : "this way")
                    + ": with the watch it would pass the 64 KB of code that Java allows in one method. Watch fewer lines, or lines in a method that it calls");
            return transform(loader, internalName, classBeingRedefined, protectionDomain, classfileBuffer);
        } catch (Throwable failure) {
            // Never let an instrumentation problem break the host application: keep the original class.
            System.err.println("[lupa] could not instrument " + internalName + ": " + failure);
            for (Probe probe : probes) {
                probe.status(Probe.Status.FAILED, "could not instrument the class: " + failure);
            }
            return null;
        }
    }

    /**
     * Classes compiled for Java 5 or older may use the JSR and RET instructions for finally blocks.
     * Frames cannot be computed for those, so such methods are rewritten first with the subroutine
     * copied to each place that calls it, which is what newer compilers produce anyway.
     */
    private static void inlineSubroutines(ClassNode classNode) {
        for (int i = 0; i < classNode.methods.size(); i++) {
            MethodNode method = classNode.methods.get(i);
            boolean uses = false;
            for (AbstractInsnNode node = method.instructions.getFirst(); node != null && !uses; node = node.getNext()) {
                uses = node.getOpcode() == Opcodes.JSR || node.getOpcode() == Opcodes.RET;
            }
            if (uses) {
                String[] exceptions = method.exceptions == null ? null : method.exceptions.toArray(new String[0]);
                JSRInlinerAdapter inlined = new JSRInlinerAdapter(null, method.access, method.name, method.desc, method.signature, exceptions);
                method.accept(inlined);
                classNode.methods.set(i, inlined);
            }
        }
    }

    private static final int NEARBY = 8;
    private static final String TRACE = "dev/lupa/agent/TraceHook";

    /**
     * Makes a method report when it is entered and when it is left, by return or by exception, so a trace can draw the call tree.
     * Constructors, static initialisers, bridges, synthetic methods and very small methods (getters, setters) are left alone.
     */
    private static boolean traceWrap(String className, MethodNode method) {
        int skipped = Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE | Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC;
        if ((method.access & skipped) != 0 || method.name.startsWith("<") || method.instructions.size() == 0) {
            return false;
        }
        int real = 0;
        int first = 0;
        int last = 0;
        for (AbstractInsnNode node = method.instructions.getFirst(); node != null; node = node.getNext()) {
            if (node.getOpcode() >= 0) {
                real++;
            }
            if (node instanceof LineNumberNode) {
                int line = ((LineNumberNode) node).line;
                first = first == 0 ? line : Math.min(first, line);
                last = Math.max(last, line);
            }
        }
        if (real < 8 || first == 0) {
            return false;
        }
        LabelNode start = new LabelNode();
        LabelNode end = new LabelNode();
        LabelNode handler = new LabelNode();
        InsnList code = method.instructions;
        for (AbstractInsnNode node = code.getFirst(); node != null; node = node.getNext()) {
            int opcode = node.getOpcode();
            if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN) {
                code.insertBefore(node, new MethodInsnNode(Opcodes.INVOKESTATIC, TRACE, "exit", "()V", false));
            }
        }
        InsnList enter = new InsnList();
        enter.add(new LdcInsnNode(className));
        enter.add(new LdcInsnNode(method.name));
        enter.add(pushInt(first));
        enter.add(pushInt(last));
        enter.add(new MethodInsnNode(Opcodes.INVOKESTATIC, TRACE, "enter", "(Ljava/lang/String;Ljava/lang/String;II)V", false));
        enter.add(start);
        code.insert(enter);
        code.add(end);
        code.add(handler);
        code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, TRACE, "exit", "()V", false));
        code.add(new InsnNode(Opcodes.ATHROW));
        method.tryCatchBlocks.add(new org.objectweb.asm.tree.TryCatchBlockNode(start, end, handler, null));
        return true;
    }

    /** The methods the probe's lines are in. */
    private static List<MethodNode> methodsWith(ClassNode classNode, Probe probe) {
        int first = probe.endLine > probe.line ? probe.line : lineWithCode(classNode, probe.line);
        int last = Math.max(first, probe.endLine);
        List<MethodNode> found = new ArrayList<>();
        for (MethodNode method : classNode.methods) {
            for (AbstractInsnNode node = method.instructions.getFirst(); node != null; node = node.getNext()) {
                if (node instanceof LineNumberNode && ((LineNumberNode) node).line >= first && ((LineNumberNode) node).line <= last) {
                    found.add(method);
                    break;
                }
            }
        }
        return found;
    }

    /** Puts a report on every line of the block that has code. Returns how many lines got one. */
    private static int injectBlock(ClassNode classNode, Probe probe) {
        java.util.TreeSet<Integer> lines = new java.util.TreeSet<>();
        for (MethodNode method : classNode.methods) {
            for (AbstractInsnNode node = method.instructions.getFirst(); node != null; node = node.getNext()) {
                if (node instanceof LineNumberNode) {
                    int line = ((LineNumberNode) node).line;
                    if (line >= probe.line && line <= probe.endLine) {
                        lines.add(line);
                    }
                }
            }
        }
        BlockCalls calls = probe.trace ? null : new BlockCalls(classNode, probe);
        int placed = 0;
        for (int line : lines) {
            boolean counted = false;
            boolean outer = false;
            for (MethodNode method : classNode.methods) {
                boolean lambda = method.name.startsWith("lambda$");
                // A lambda written on the line that calls it has the same line number as that line: the
                // body gets its own report (marked as the lambda's), so the screen can tell whether it ran.
                if ((lambda || !outer) && inject(classNode, method, probe, line, calls)) {
                    counted = true;
                    outer |= !lambda;
                }
            }
            if (counted) {
                placed++;
            }
        }
        if (calls != null) {
            calls.insertEntries();
        }
        return placed;
    }

    /** The wanted line if it has code, else the closest line after it that has, else 0. */
    private static int lineWithCode(ClassNode classNode, int wanted) {
        int best = 0;
        for (MethodNode method : classNode.methods) {
            for (AbstractInsnNode node = method.instructions.getFirst(); node != null; node = node.getNext()) {
                if (node instanceof LineNumberNode) {
                    int line = ((LineNumberNode) node).line;
                    if (line >= wanted && line <= wanted + NEARBY && (best == 0 || line < best)) {
                        best = line;
                    }
                }
            }
        }
        return best;
    }

    /**
     * Inserts the reporting call at the first instruction of the probe's line. Returns false if the line is not in this method.
     * The compiler copies the body of a finally block to every way out of the try, so a line can have several places;
     * each of them reports, see {@link LineEntries}.
     *
     * @param calls tells the calls of the block's methods apart; null for a watch on one line
     */
    private static boolean inject(ClassNode classNode, MethodNode method, Probe probe, int line, BlockCalls calls) {
        List<AbstractInsnNode> places = LineEntries.of(method, line);
        // The variables in scope are read off before anything is inserted: inserting moves positions.
        List<List<LocalVariableNode>> visible = new ArrayList<>();
        for (AbstractInsnNode place : places) {
            visible.add(localsInScope(method, place));
        }
        int call = calls == null || places.isEmpty() ? -1 : calls.variable(method);
        String mark = (method.name.startsWith("lambda$") ? "L" : "") + (call >= 0 && calls.begins(method, line) ? "N" : "");
        for (int i = 0; i < places.size(); i++) {
            List<LocalVariableNode> locals = visible.get(i);
            method.instructions.insertBefore(places.get(i),
                    reportingCode(probe, line, locals, capturedInScope(classNode, method, locals), classNode.name, mark, call));
            keepFramesOnNew(method, places.get(i));
        }
        if (!places.isEmpty()) {
            probe.placedIn(method.name, LineEntries.range(method));
        }
        return !places.isEmpty();
    }

    /**
     * While the arguments of "new X(a ? b : c)" are worked out, the frames name the unfinished object by the position of its
     * NEW instruction. When the line begins with that instruction, the position they name is the one of the line, and
     * the report now stands between the two. The instruction gets a label of its own, and the frames name that one.
     */
    private static void keepFramesOnNew(MethodNode method, AbstractInsnNode place) {
        if (place.getOpcode() != Opcodes.NEW) {
            return;
        }
        LabelNode own = new LabelNode();
        boolean named = false;
        for (AbstractInsnNode node = method.instructions.getFirst(); node != null; node = node.getNext()) {
            if (node instanceof FrameNode) {
                named |= rename(((FrameNode) node).local, method, place, own);
                named |= rename(((FrameNode) node).stack, method, place, own);
            }
        }
        if (named) {
            method.instructions.insertBefore(place, own);
        }
    }

    /** The NEW instruction a frame means: the first one after its label. A report has none, so one in between does not matter. */
    private static AbstractInsnNode nextNew(LabelNode label) {
        AbstractInsnNode node = label;
        while (node != null && node.getOpcode() != Opcodes.NEW) {
            node = node.getNext();
        }
        return node;
    }

    private static boolean rename(List<Object> types, MethodNode method, AbstractInsnNode place, LabelNode own) {
        boolean renamed = false;
        for (int i = 0; types != null && i < types.size(); i++) {
            if (types.get(i) instanceof LabelNode && nextNew((LabelNode) types.get(i)) == place) {
                types.set(i, own);
                renamed = true;
            }
        }
        return renamed;
    }

    private static List<LocalVariableNode> localsInScope(MethodNode method, AbstractInsnNode at) {
        List<LocalVariableNode> visible = new ArrayList<>();
        if (method.localVariables == null) {
            return visible;
        }
        InsnList instructions = method.instructions;
        int position = instructions.indexOf(at);
        boolean constructor = "<init>".equals(method.name);
        for (LocalVariableNode local : method.localVariables) {
            // "this" is not usable in a constructor until the super constructor has run.
            if ((constructor && local.index == 0) || madeByCompiler(local.name)) {
                continue;
            }
            if (instructions.indexOf(local.start) <= position && position < instructions.indexOf(local.end)) {
                visible.add(local);
            }
        }
        return visible;
    }

    /**
     * Helper variables that the Kotlin compiler adds where it copies in an inline function such as map or let:
     * "$i$f$map", "$i$a$-let-MainKt$total$1", "destination$iv$iv". Nobody wrote them, and they bury the others.
     * "$this$apply" stays: it is the object that "this" means inside the block.
     */
    static boolean madeByCompiler(String variable) {
        return variable.startsWith("$i$") || variable.endsWith("$iv");
    }

    /**
     * The synthetic fields of a class that hold variables captured from the method around it, such
     * as {@code val$v} in an anonymous class. A line inside such a class reads the variable through
     * the field, not through a local slot, so the local variable table never mentions it.
     */
    static List<FieldNode> capturedFields(ClassNode classNode) {
        List<FieldNode> captured = new ArrayList<>();
        if (classNode.fields == null) {
            return captured;
        }
        for (FieldNode field : classNode.fields) {
            if ((field.access & Opcodes.ACC_STATIC) == 0 && (field.access & Opcodes.ACC_SYNTHETIC) != 0
                    && ValueFormatter.capturedName(field.name) != null) {
                captured.add(field);
            }
        }
        return captured;
    }

    /**
     * The captured variables a line can read as its own: those of an instance method that no visible
     * local variable shadows. A constructor is left out because "this" cannot be used freely there,
     * as with the "this" local itself.
     */
    private static List<FieldNode> capturedInScope(
            ClassNode classNode, MethodNode method, List<LocalVariableNode> visible) {
        List<FieldNode> captured = new ArrayList<>();
        if ((method.access & Opcodes.ACC_STATIC) != 0 || "<init>".equals(method.name)
                || "<clinit>".equals(method.name)) {
            return captured;
        }
        java.util.Set<String> localNames = new java.util.HashSet<>();
        for (LocalVariableNode local : visible) {
            localNames.add(local.name);
        }
        for (FieldNode field : capturedFields(classNode)) {
            if (!localNames.contains(ValueFormatter.capturedName(field.name))) {
                captured.add(field);
            }
        }
        return captured;
    }

    private static InsnList reportingCode(Probe probe, int line, List<LocalVariableNode> locals,
                                          List<FieldNode> captured, String owner, String mark, int call) {
        int total = locals.size() + captured.size();
        InsnList code = new InsnList();
        // The line travels with the id, so a hit can say where it really happened.
        code.add(new LdcInsnNode(probe.id + "@" + line + mark));

        code.add(pushInt(total));
        code.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/String"));
        for (int i = 0; i < locals.size(); i++) {
            code.add(new InsnNode(Opcodes.DUP));
            code.add(pushInt(i));
            code.add(new LdcInsnNode(locals.get(i).name));
            code.add(new InsnNode(Opcodes.AASTORE));
        }
        for (int i = 0; i < captured.size(); i++) {
            code.add(new InsnNode(Opcodes.DUP));
            code.add(pushInt(locals.size() + i));
            code.add(new LdcInsnNode(ValueFormatter.capturedName(captured.get(i).name)));
            code.add(new InsnNode(Opcodes.AASTORE));
        }

        code.add(pushInt(total));
        code.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"));
        for (int i = 0; i < locals.size(); i++) {
            LocalVariableNode local = locals.get(i);
            Type type = Type.getType(local.desc);
            code.add(new InsnNode(Opcodes.DUP));
            code.add(pushInt(i));
            code.add(new VarInsnNode(type.getOpcode(Opcodes.ILOAD), local.index));
            box(code, type);
            code.add(new InsnNode(Opcodes.AASTORE));
        }
        for (int i = 0; i < captured.size(); i++) {
            FieldNode field = captured.get(i);
            Type type = Type.getType(field.desc);
            code.add(new InsnNode(Opcodes.DUP));
            code.add(pushInt(locals.size() + i));
            code.add(new VarInsnNode(Opcodes.ALOAD, 0));
            code.add(new FieldInsnNode(Opcodes.GETFIELD, owner, field.name, field.desc));
            box(code, type);
            code.add(new InsnNode(Opcodes.AASTORE));
        }

        if (call >= 0) {
            code.add(new VarInsnNode(Opcodes.ALOAD, call));
        }
        code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, RUNTIME, "hit", call >= 0 ? HIT_IN_CALL_DESCRIPTOR : HIT_DESCRIPTOR, false));
        return code;
    }

    static AbstractInsnNode pushInt(int value) {
        if (value >= -1 && value <= 5) {
            return new InsnNode(Opcodes.ICONST_0 + value);
        }
        if (value <= Byte.MAX_VALUE) {
            return new IntInsnNode(Opcodes.BIPUSH, value);
        }
        if (value <= Short.MAX_VALUE) {
            return new IntInsnNode(Opcodes.SIPUSH, value);
        }
        return new LdcInsnNode(value);
    }

    static void box(InsnList code, Type type) {
        String owner;
        switch (type.getSort()) {
            case Type.BOOLEAN: owner = "java/lang/Boolean"; break;
            case Type.BYTE: owner = "java/lang/Byte"; break;
            case Type.CHAR: owner = "java/lang/Character"; break;
            case Type.SHORT: owner = "java/lang/Short"; break;
            case Type.INT: owner = "java/lang/Integer"; break;
            case Type.FLOAT: owner = "java/lang/Float"; break;
            case Type.LONG: owner = "java/lang/Long"; break;
            case Type.DOUBLE: owner = "java/lang/Double"; break;
            default: return; // objects and arrays need no boxing
        }
        String descriptor = "(" + type.getDescriptor() + ")L" + owner + ";";
        code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, owner, "valueOf", descriptor, false));
    }
}
