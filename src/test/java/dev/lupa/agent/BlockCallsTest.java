package dev.lupa.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import shop.Calls;

/** The captures of a block watch say which call they belong to. */
class BlockCallsTest {

    private int first;
    private Class<?> watched;
    private long before;

    @BeforeEach
    void rememberWhereTheEventsAre() {
        List<LupaRuntime.Event> events = LupaRuntime.events();
        before = events.isEmpty() ? 0 : events.get(events.size() - 1).sequence;
    }

    /** Watches a method from {@code skipFirst} lines after its first one to {@code skipLast} lines before its last one. */
    private void watch(String name, int skipFirst, int skipLast) throws Exception {
        byte[] original;
        try (InputStream in = Calls.class.getResourceAsStream("Calls.class")) {
            original = in.readAllBytes();
        }
        ClassNode node = new ClassNode();
        new ClassReader(original).accept(node, 0);
        int[] range = null;
        for (MethodNode method : node.methods) {
            range = method.name.equals(name) ? LineEntries.range(method) : range;
        }
        first = range[0] + skipFirst;
        ProbeRegistry registry = new ProbeRegistry();
        LupaRuntime.init(registry, null, false);
        Probe probe = registry.create(Probe.Kind.LINE, Calls.class.getName(), first, List.of(), null, 1000, 100, 60);
        probe.endLine = range[1] - skipLast;
        byte[] changed = new ProbeTransformer(registry).transform(null, "shop/Calls", Calls.class, null, original);
        assertEquals(Probe.Status.ACTIVE, probe.status(), probe.note());
        watched = new ClassLoader(getClass().getClassLoader()) {
            Class<?> define() {
                return defineClass(Calls.class.getName(), changed, 0, changed.length);
            }
        }.define();
    }

    private Object call(String method, int argument) {
        try {
            return watched.getMethod(method, int.class).invoke(null, argument);
        } catch (ReflectiveOperationException broken) {
            throw new AssertionError(broken);
        }
    }

    /** For each run, in the order they began: the lines it reported, counted from the first watched one, with "L" for a lambda. */
    private List<String> runs() {
        Map<Long, String> runs = new LinkedHashMap<>();
        for (LupaRuntime.Event event : LupaRuntime.eventsAfter(before)) {
            assertTrue(event.run > 0, "no run on " + event.location);
            int line = Integer.parseInt(event.location.substring(event.location.lastIndexOf(':') + 1)) - first;
            runs.merge(event.run, line + (event.location.contains(".lambda:") ? "L" : ""), (a, b) -> a + " " + b);
        }
        return new ArrayList<>(runs.values());
    }

    @Test
    void callsOnThreeThreadsAtOnceAreThreeRunsWithTheirOwnValues() throws Exception {
        watch("handle", 0, 0);
        watched.getField("together").set(null, new CyclicBarrier(3));
        Calls.atOnce(order -> call("handle", order), 1, 2, 3);
        assertEquals(List.of("0 1 2 3 4 5", "0 1 2 3 4 5", "0 1 2 3 4 5"), runs());
        Map<Long, String> orders = new LinkedHashMap<>();
        for (LupaRuntime.Event event : LupaRuntime.eventsAfter(before)) {
            String order = event.text.substring(0, "order=1".length());
            assertEquals(order, orders.computeIfAbsent(event.run, run -> order));
        }
        assertEquals(3, orders.values().stream().distinct().count());
    }

    @Test
    void aLambdaOnTheFirstLineStaysInTheRunOfItsMethod() throws Exception {
        watch("lambdaFirst", 0, 0);
        call("lambdaFirst", 1);
        call("lambdaFirst", 2);
        assertEquals(List.of("0 0L 0L 0L 1 2", "0 0L 0L 0L 1 2"), runs());
    }

    @Test
    void aLambdaInsideALambdaBelongsToTheMethodToo() throws Exception {
        watch("nested", 0, 0);
        call("nested", 1);
        assertEquals(List.of("0 1 2L 3L 2L 3L 4"), runs());
    }

    @Test
    void aMethodThatCallsItselfHasOneRunForEachCall() throws Exception {
        watch("down", 0, 0);
        assertEquals(6, call("down", 3));
        assertEquals(List.of("0 1 2 3", "0 1 2 3", "0 1 2 3"), runs());
    }

    @Test
    void aLambdaOnAnotherThreadIsARunOfItsOwn() throws Exception {
        watch("elsewhere", 0, 0);
        call("elsewhere", 1);
        assertEquals(List.of("0 1 3 4 5", "2L"), runs());
    }

    @Test
    void theWholeMethodIsOneRunHoweverOftenItsLoopGoesRound() throws Exception {
        watch("looped", 0, 0);
        call("looped", 2);
        assertEquals(1, runs().size());
    }

    @Test
    void theBodyOfALoopIsOneRunForEachTimeItIsPassed() throws Exception {
        watch("looped", 2, 1);
        call("looped", 3);
        assertEquals(3, runs().size());
        assertEquals(1, runs().stream().distinct().count());
    }

    @Test
    void theAddedVariableDisturbsNoOtherOne() throws Exception {
        watch("mixed", 0, 0);
        assertEquals(Calls.mixed(1), call("mixed", 1));
        assertEquals(Calls.mixed(5), call("mixed", 5));
        assertEquals(2, runs().size());
        for (LupaRuntime.Event event : LupaRuntime.eventsAfter(before)) {
            assertTrue(event.text.contains("order="), event.text);
        }
    }

    @Test
    void aConstructorCanBeWatchedAsABlock() throws Exception {
        watch("<init>", 0, 0);
        Object made = watched.getConstructor(int.class).newInstance(4);
        assertEquals(8L, watched.getMethod("made").invoke(made));
        assertEquals(1, runs().size());
    }

    @Test
    void theNameOfALambdaTellsWhereItIsWritten() {
        assertEquals("handle", BlockCalls.enclosingName("lambda$handle$0"));
        assertEquals("a$b", BlockCalls.enclosingName("lambda$a$b$12"));
        assertEquals("<init>", BlockCalls.enclosingName("lambda$new$1"));
        assertEquals("<clinit>", BlockCalls.enclosingName("lambda$static$1"));
        assertEquals("handle", BlockCalls.enclosingName("handle$lambda$1$lambda$0"));
        assertNull(BlockCalls.enclosingName("handle"));
        assertNotEquals("handle", BlockCalls.enclosingName("lambda$handler$0"));
    }
}
