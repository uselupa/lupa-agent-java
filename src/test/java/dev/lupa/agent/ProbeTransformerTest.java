package dev.lupa.agent;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ProbeTransformerTest {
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
