package dev.lupa.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import shop.FinallyLines;

/** A watched line reports once each time it runs, whichever copy of it the compiler made is the one that runs. */
class LineEntriesTest {

    /** Runs the method once to learn its line, then watches that line and answers how often it reports for each call. */
    private static List<Integer> reports(String method, int... arguments) throws Exception {
        FinallyLines.LINES.clear();
        call(FinallyLines.class, method, arguments[0]);
        int line = FinallyLines.LINES.get(0);

        ProbeRegistry registry = new ProbeRegistry();
        LupaRuntime.init(registry, null, false);
        Probe probe = registry.create(Probe.Kind.LINE, FinallyLines.class.getName(), line, List.of(), null, 1000, 100, 60);
        byte[] original;
        try (InputStream in = FinallyLines.class.getResourceAsStream("FinallyLines.class")) {
            original = in.readAllBytes();
        }
        byte[] changed = new ProbeTransformer(registry).transform(null, FinallyLines.class.getName().replace('.', '/'), FinallyLines.class, null, original);
        assertEquals(Probe.Status.ACTIVE, probe.status(), probe.note());
        Class<?> watched = new ClassLoader(LineEntriesTest.class.getClassLoader()) {
            Class<?> define() {
                return defineClass(FinallyLines.class.getName(), changed, 0, changed.length);
            }
        }.define();
        List<Integer> result = new ArrayList<>();
        for (int argument : arguments) {
            int before = probe.hits();
            call(watched, method, argument);
            result.add(probe.hits() - before);
        }
        return result;
    }

    private static void call(Class<?> type, String method, int argument) throws Exception {
        try {
            type.getMethod(method, int.class).invoke(null, argument);
        } catch (java.lang.reflect.InvocationTargetException thrown) {
            if (!(thrown.getCause() instanceof ArithmeticException)) {
                throw thrown;
            }
        }
    }

    @Test
    void aFinallyLineReportsAfterNormalCompletionAndAfterACaughtException() throws Exception {
        assertEquals(List.of(1, 1, 1), reports("caught", 1, 0, 1));
    }

    @Test
    void aFinallyLineReportsWhenNobodyCatchesTheException() throws Exception {
        assertEquals(List.of(1, 1), reports("uncaught", 1, 0));
    }

    @Test
    void aNestedFinallyLineReportsOnBothWays() throws Exception {
        assertEquals(List.of(1, 1), reports("nested", 1, 0));
    }

    @Test
    void aFinallyLineReportsOncePerPassWithReturnAndContinue() throws Exception {
        assertEquals(List.of(3, 1, 2), reports("returning", 9, 0, 1));
    }

    @Test
    void theHeadOfALoopReportsOnce() throws Exception {
        assertEquals(List.of(1, 1), reports("loopHead", 5, 0));
    }

    @Test
    void aStatementOverSeveralLinesReportsOnce() throws Exception {
        assertEquals(List.of(1), reports("overLines", 5));
    }
}
