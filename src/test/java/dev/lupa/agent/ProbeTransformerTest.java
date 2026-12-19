package dev.lupa.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodNode;

class ProbeTransformerTest {
    private static Object captured(double v) {
        return sample.CapturedRule.captured(v);
    }

    private static ClassNode read(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        return node;
    }

    private static byte[] bytesOf(Class<?> type) throws Exception {
        String internal = type.getName().replace('.', '/');
        try (InputStream in = ProbeTransformerTest.class.getClassLoader().getResourceAsStream(internal + ".class")) {
            assertNotNull(in, internal + ".class not found");
            return in.readAllBytes();
        }
    }

    private static int firstLine(byte[] bytes, String method) {
        for (MethodNode node : read(bytes).methods) {
            if (node.name.equals(method)) {
                for (AbstractInsnNode insn = node.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof LineNumberNode) {
                        return ((LineNumberNode) insn).line;
                    }
                }
            }
        }
        return fail("no line numbers in " + method);
    }

    private static List<FieldInsnNode> fieldReads(ClassNode node, String method) {
        List<FieldInsnNode> reads = new ArrayList<>();
        for (MethodNode candidate : node.methods) {
            if (method == null || candidate.name.equals(method)) {
                for (AbstractInsnNode insn = candidate.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof FieldInsnNode && insn.getOpcode() == Opcodes.GETFIELD) {
                        reads.add((FieldInsnNode) insn);
                    }
                }
            }
        }
        return reads;
    }

    private static List<String> constants(ClassNode node, String method) {
        List<String> constants = new ArrayList<>();
        for (MethodNode candidate : node.methods) {
            if (method == null || candidate.name.equals(method)) {
                for (AbstractInsnNode insn = candidate.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof LdcInsnNode && insn.getOpcode() == Opcodes.LDC) {
                        constants.add(String.valueOf(((LdcInsnNode) insn).cst));
                    }
                }
            }
        }
        return constants;
    }

    @Test
    void aLineInsideAnAnonymousClassReportsItsCapturedVariableByItsSourceName() throws Exception {
        Object rule = captured(3.5);
        Class<?> type = rule.getClass();
        byte[] bytes = bytesOf(type);
        int line = firstLine(bytes, "apply");

        ProbeRegistry registry = new ProbeRegistry();
        Probe probe = registry.create(Probe.Kind.LINE, type.getName(), line, List.of(), null, 10, 100, 600);
        byte[] transformed = new ProbeTransformer(registry).transform(
                ProbeTransformerTest.class.getClassLoader(), type.getName().replace('.', '/'), type, null, bytes);

        assertNotNull(transformed);
        assertEquals(Probe.Status.ACTIVE, probe.status(), probe.note());
        ClassNode node = read(transformed);
        assertTrue(constants(node, "apply").contains("v"), constants(node, "apply").toString());
        assertTrue(fieldReads(node, "apply").stream().anyMatch(f -> f.name.equals("val$v")),
                fieldReads(node, "apply").toString());
    }

    @Test
    void anExceptionInsideAnAnonymousClassReportsItsCapturedVariableByItsSourceName() throws Exception {
        Object rule = captured(3.5);
        Class<?> type = rule.getClass();
        byte[] bytes = bytesOf(type);

        ProbeRegistry registry = new ProbeRegistry();
        Probe probe = registry.create(Probe.Kind.EXCEPTION, type.getName(), 0, List.of(), null, 10, 100, 600);
        byte[] transformed = new ProbeTransformer(registry).transform(
                ProbeTransformerTest.class.getClassLoader(), type.getName().replace('.', '/'), type, null, bytes);

        assertNotNull(transformed);
        assertEquals(Probe.Status.ACTIVE, probe.status(), probe.note());
        ClassNode node = read(transformed);
        assertTrue(constants(node, "fail").stream().anyMatch(text -> text.contains("v|0|0")),
                constants(node, "fail").toString());
        assertTrue(fieldReads(node, "fail").stream().anyMatch(f -> f.name.equals("val$v")),
                fieldReads(node, "fail").toString());
    }
}
