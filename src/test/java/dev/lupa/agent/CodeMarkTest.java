package dev.lupa.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodNode;
import shop.Calls;

/** The text that tells whether the code under a watch is still the same. */
class CodeMarkTest {

    private static ClassNode read() throws Exception {
        ClassNode node = new ClassNode();
        try (InputStream in = Calls.class.getResourceAsStream("Calls.class")) {
            new ClassReader(in).accept(node, 0);
        }
        return node;
    }

    private static MethodNode method(ClassNode node, String name) {
        return node.methods.stream().filter(method -> method.name.equals(name)).findFirst().orElseThrow();
    }

    /** The mark the transformer gives to a watch on this line, with {@code others} more watches on the class. */
    private static String mark(ClassNode node, int line, int others) {
        ClassWriter writer = new ClassWriter(0);
        node.accept(writer);
        ProbeRegistry registry = new ProbeRegistry();
        for (int i = 0; i < others; i++) {
            registry.create(Probe.Kind.LINE, "shop.Calls", line, List.of(), null, 10, 10, 60).endLine = line + 4;
        }
        Probe probe = registry.create(Probe.Kind.LINE, "shop.Calls", line, List.of(), null, 10, 10, 60);
        LupaRuntime.init(registry, null, false);
        new ProbeTransformer(registry).transform(null, "shop/Calls", Calls.class, null, writer.toByteArray());
        assertTrue(probe.code.startsWith("java:"), probe.code);
        return probe.code;
    }

    @Test
    void theSameCodeHasTheSameMarkHoweverManyWatchesThereAre() throws Exception {
        int line = LineEntries.range(method(read(), "handle"))[0];
        assertEquals(mark(read(), line, 0), mark(read(), line, 2));
    }

    @Test
    void movedCodeHasAnotherMark() throws Exception {
        int line = LineEntries.range(method(read(), "handle"))[0];
        ClassNode moved = read();
        for (MethodNode method : moved.methods) {
            for (AbstractInsnNode node = method.instructions.getFirst(); node != null; node = node.getNext()) {
                if (node instanceof LineNumberNode) {
                    ((LineNumberNode) node).line += 6;
                }
            }
        }
        assertNotEquals(mark(read(), line, 0), mark(moved, line + 6, 0));
    }

    @Test
    void aChangeInAnotherMethodLeavesTheMarkAlone() throws Exception {
        int line = LineEntries.range(method(read(), "handle"))[0];
        ClassNode changed = read();
        method(changed, "nested").name = "renamed";
        assertEquals(mark(read(), line, 0), mark(changed, line, 0));
    }
}
