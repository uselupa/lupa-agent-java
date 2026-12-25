package dev.lupa.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ProbeTransformerTest {
    /** A method of 63 KB, one statement on each line. */
    private static byte[] longMethod() {
        org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
        writer.visit(61, 1, "shop/Long", null, "java/lang/Object", null);
        org.objectweb.asm.MethodVisitor method = writer.visitMethod(9, "all", "(I)I", null, null);
        method.visitCode();
        for (int line = 1; line <= 21_000; line++) {
            org.objectweb.asm.Label here = new org.objectweb.asm.Label();
            method.visitLabel(here);
            method.visitLineNumber(line, here);
            method.visitIincInsn(0, 1);
        }
        method.visitVarInsn(21, 0);
        method.visitInsn(172);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    @Test
    void aWatchThatDoesNotFitInAMethodDoesNotTakeTheOthersWithIt() {
        ProbeRegistry registry = new ProbeRegistry();
        Probe first = registry.create(Probe.Kind.LINE, "shop.Long", 100, java.util.List.of(), null, 10, 10, 60);
        ProbeTransformer transformer = new ProbeTransformer(registry);
        assertNotNull(transformer.transform(null, "shop/Long", Object.class, null, longMethod()));
        Probe block = null;
        for (int from = 1; from < 20_000 && (block == null || block.status() == Probe.Status.ACTIVE); from += 100) {
            block = registry.create(Probe.Kind.LINE, "shop.Long", from, java.util.List.of(), null, 10, 10, 60);
            block.endLine = from + 59;
            assertNotNull(transformer.transform(null, "shop/Long", Object.class, null, longMethod()));
        }
        assertEquals(Probe.Status.FAILED, block.status());
        assertTrue(block.note().startsWith("the method all is too long to watch all these lines"), block.note());
        assertEquals(Probe.Status.ACTIVE, first.status());
    }

    @ParameterizedTest
    @ValueSource(strings = {"$i$f$mapTo", "$i$a$-let-MainKt$total$1", "$this$map$iv", "destination$iv$iv", "item$iv$iv"})
    void helperVariablesOfInlineFunctionsAreLeftOut(String name) {
        assertTrue(ProbeTransformer.madeByCompiler(name));
    }

    @ParameterizedTest
    @ValueSource(strings = {"it", "this", "iv", "total", "price$", "$this$apply", "$i", "i$iv2"})
    void variablesThatAPersonWroteAreKept(String name) {
        assertFalse(ProbeTransformer.madeByCompiler(name));
    }
}
