package dev.lupa.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import shop.Choices;

/** A line such as "return new X(a ? b : c)" can be watched: the JVM accepts the class, and the line still does the same. */
class ChoiceInNewTest {

    private final ProbeRegistry registry = new ProbeRegistry();

    private String run(String method, int watches, boolean block) throws Exception {
        byte[] original;
        try (InputStream in = Choices.class.getResourceAsStream("Choices.class")) {
            original = in.readAllBytes();
        }
        ClassNode node = new ClassNode();
        new ClassReader(original).accept(node, 0);
        int[] range = null;
        for (MethodNode one : node.methods) {
            range = one.name.equals(method) ? LineEntries.range(one) : range;
        }
        LupaRuntime.init(registry, null, false);
        for (int i = 0; i < watches; i++) {
            Probe probe = registry.create(Probe.Kind.LINE, Choices.class.getName(), range[0], List.of(), null, 1000, 100, 60);
            probe.endLine = block ? range[1] + 1 : 0;
        }
        byte[] changed = new ProbeTransformer(registry).transform(null, "shop/Choices", Choices.class, null, original);
        Class<?> watched = new ClassLoader(getClass().getClassLoader()) {
            Class<?> define() {
                return defineClass(Choices.class.getName(), changed, 0, changed.length);
            }
        }.define();
        StringBuilder results = new StringBuilder();
        for (boolean yes : new boolean[] {true, false}) {
            try {
                results.append(watched.getMethod(method, boolean.class).invoke(null, yes)).append(' ');
            } catch (InvocationTargetException thrown) {
                results.append(thrown.getCause().getMessage()).append(' ');
            }
        }
        for (Probe probe : registry.all()) {
            assertEquals(true, probe.hits() >= 2, method + " was captured " + probe.hits() + " times");
        }
        return results.toString().trim();
    }

    @ParameterizedTest
    @ValueSource(strings = {"one", "inside", "overLines", "two", "thrown"})
    void theJvmAcceptsTheLineAndItDoesTheSame(String method) throws Exception {
        String expected = method.equals("inside") ? "yes1 no2" : method.equals("two") ? "ac bd" : "yes no";
        assertEquals(expected, run(method, 1, false));
    }

    @ParameterizedTest
    @ValueSource(strings = {"one", "inside", "overLines", "two", "thrown"})
    void alsoInABlockWatch(String method) throws Exception {
        String expected = method.equals("inside") ? "yes1 no2" : method.equals("two") ? "ac bd" : "yes no";
        assertEquals(expected, run(method, 1, true));
    }

    @Test
    void severalWatchesOnTheLineAreFineToo() throws Exception {
        assertEquals("yes no", run("one", 3, false));
    }
}
