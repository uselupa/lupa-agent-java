package dev.lupa.agent;

import java.lang.instrument.Instrumentation;
import java.lang.ref.WeakReference;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Entry point called by instrumented application code. Everything here must be cheap and must
 * never throw into the application: a debugging aid may not change the behaviour it observes.
 */
public final class LupaRuntime {

    private static final int MAX_EVENTS = 200;

    private static volatile ProbeRegistry registry;
    private static volatile Instrumentation instrumentation;
    private static volatile boolean printing = true;
    private static long lastSequence; // guarded by EVENTS
    private static final Deque<Event> EVENTS = new ArrayDeque<>();
    private static final Set<String> CLEANED_UP = ConcurrentHashMap.newKeySet();
    private static final ThreadLocal<Boolean> REPORTING = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final Set<String> RETRANSFORM_QUEUED = ConcurrentHashMap.newKeySet();
    private static final Map<String, Variable[]> VARIABLES = new ConcurrentHashMap<>();
    private static final ThreadLocal<InFlight> IN_FLIGHT = new ThreadLocal<>();
    private static final int MAX_MESSAGE = 200;
    private static final AtomicLong RUNS = new AtomicLong();
    private static final StackWalker STACK = StackWalker.getInstance();

    /** For each method that hands work to a lambda, the call of it that reported last on this thread. */
    private static final ThreadLocal<Map<String, Call>> LAST_CALLS = ThreadLocal.withInitial(LastCalls::new);

    private LupaRuntime() {
    }

    static void init(ProbeRegistry probeRegistry, Instrumentation inst, boolean printToStandardError) {
        registry = probeRegistry;
        instrumentation = inst;
        printing = printToStandardError;
    }

    /** Captured values always go to the in-memory event list; this copy to standard error is optional. */
    private static void print(String line) {
        if (printing) {
            System.err.println(line);
        }
    }

    /**
     * Called from injected bytecode at the start of a method that a block watch covers. The answer stays in a variable
     * of that call and comes back with every line it reports, so calls that run at the same time are told apart.
     *
     * @param place null, or "p1@handle" for a method whose lambdas are watched too, or ">p1@handle" for such a lambda
     */
    public static Object enter(String place) {
        return new Call(place);
    }

    /** Called from injected bytecode with the local variables visible at the probe's line. */
    public static void hit(String probeId, String[] names, Object[] values) {
        hit(probeId, names, values, null);
    }

    /** The same for a line of a block, with what {@link #enter} gave to this call of the method. */
    public static void hit(String probeId, String[] names, Object[] values, Object call) {
        if (REPORTING.get()) {
            return; // formatting a value must not re-enter a probe
        }
        REPORTING.set(Boolean.TRUE);
        try {
            ProbeRegistry current = registry;
            int at = probeId.indexOf('@');
            int end = probeId.length();
            // "p1@12N": the block is a part of the method, and passing this line begins it anew, as in the body of a loop
            boolean begins = at >= 0 && probeId.endsWith("N");
            end -= begins ? 1 : 0;
            // "p1@12L": the line ran inside the body of a lambda, not in the method that holds the lambda
            boolean inLambda = at >= 0 && probeId.charAt(end - 1) == 'L';
            end -= inLambda ? 1 : 0;
            int line = at < 0 ? 0 : Integer.parseInt(probeId.substring(at + 1, end));
            Probe probe = current == null ? null : current.get(at < 0 ? probeId : probeId.substring(0, at));
            if (probe == null) {
                return;
            }
            if (probe.trace) {
                Trace.line(probe, line, names, values);
                return;
            }
            Call inCall = call instanceof Call ? (Call) call : null;
            if (inCall != null) {
                inCall.reached(begins);
            }
            if (probe.condition != null && !probe.condition.holds(names, values)) {
                if (!probe.hasWarning()) {
                    String why = probe.condition.unreadable(names, values);
                    if (why != null) {
                        probe.warn(why);
                    }
                }
                return;
            }
            if (!probe.tryHit()) {
                if (probe.status() == Probe.Status.EXPIRED) {
                    removeCodeLater(probe);
                }
                return;
            }
            String text = render(probe, names, values);
            String where = inLambda ? Probe.simpleName(probe.className) + ".lambda:" + line : probe.locationAt(line);
            record(new Event(Instant.now().toString(), probe.id, where, text, inCall == null ? 0 : inCall.run(probe.className)));
            print("[lupa] " + where + "  " + text);
        } catch (Throwable ignored) {
            // swallow: the application must keep running exactly as before
        } finally {
            REPORTING.set(Boolean.FALSE);
        }
    }

    /**
     * Called from the handler that wraps each method of a watched class, with the exception that is
     * leaving the method and the values of the method's variables. The same exception arrives here
     * once per watched method it passes through; it counts as one hit.
     */
    static Instrumentation instrumentationInUse() {
        return instrumentation;
    }

    static ProbeRegistry registryInUse() {
        return registry;
    }

    public static void thrown(Throwable exception, String className, String methodName, String meta, Object[] values) {
        if (REPORTING.get()) {
            return;
        }
        REPORTING.set(Boolean.TRUE);
        try {
            ProbeRegistry current = registry;
            Probe probe = current == null ? null : current.exceptionProbeFor(className);
            if (probe == null) {
                return;
            }
            InFlight flight = IN_FLIGHT.get();
            boolean first = flight == null || flight.exception.get() != exception;
            if (first) {
                if (!probe.tryHit()) {
                    if (probe.status() == Probe.Status.EXPIRED) {
                        removeCodeLater(probe);
                    }
                    return;
                }
                flight = new InFlight(exception);
                IN_FLIGHT.set(flight);
            }
            String key = className + '#' + methodName;
            int depth = flight.seen.merge(key, 1, Integer::sum) - 1; // recursion: the nth frame of this method
            int line = lineOf(exception, className, methodName, depth);

            Variable[] variables = VARIABLES.computeIfAbsent(meta, LupaRuntime::parse);
            StringBuilder text = new StringBuilder();
            List<String[]> shown = new ArrayList<>();
            for (int i = 0; i < variables.length && i < values.length; i++) {
                Variable variable = variables[i];
                // Outside these lines the variable is not assigned yet, or belongs to a scope that has ended.
                if (line <= 0 || variable.firstLine == 0 || (line >= variable.firstLine && line <= variable.lastLine)) {
                    String value = Masking.hidden(variable.name) ? Masking.MASK : ValueFormatter.format(values[i]);
                    append(text, variable.name, value);
                    shown.add(new String[] {variable.name, value});
                }
            }
            RequestHook.frame(Probe.simpleName(className) + '.' + methodName, line, shown);
            if (probe.internal) {
                return; // the agent's own watch: the values belong to the request, nothing is printed or sent
            }
            String description = describe(exception);
            String location = Probe.simpleName(className) + '.' + methodName + (line > 0 ? ":" + line : "");
            record(new Event(Instant.now().toString(), probe.id, location,
                    description + (text.length() > 0 ? " | " + text : ""), flight.run));
            if (first) {
                print("[lupa] exception " + description);
            }
            print("[lupa]   at " + location + (text.length() > 0 ? "  " + text : ""));
        } catch (Throwable ignored) {
            // swallow: the exception the application threw continues on its way untouched
        } finally {
            REPORTING.set(Boolean.FALSE);
        }
    }

    /** The exception's class and, when the JDK itself supplies it, its message. Application code is not run. */
    private static String describe(Throwable exception) {
        String name = exception.getClass().getName();
        try {
            if (exception.getClass().getMethod("getMessage").getDeclaringClass().getClassLoader() == null) {
                String message = exception.getMessage();
                if (message != null) {
                    message = Masking.scrub(message);
                    return name + ": " + (message.length() > MAX_MESSAGE ? message.substring(0, MAX_MESSAGE) + "..." : message);
                }
            }
        } catch (Throwable unavailable) {
            // fall through to the bare class name
        }
        return name;
    }

    private static int lineOf(Throwable exception, String className, String methodName, int depth) {
        if (exception.getClass().getClassLoader() != null && overridesStackTrace(exception.getClass())) {
            return 0;
        }
        int remaining = depth;
        for (StackTraceElement frame : exception.getStackTrace()) {
            if (frame.getClassName().equals(className) && frame.getMethodName().equals(methodName) && remaining-- == 0) {
                return frame.getLineNumber();
            }
        }
        return 0;
    }

    private static boolean overridesStackTrace(Class<?> type) {
        try {
            return type.getMethod("getStackTrace").getDeclaringClass() != Throwable.class;
        } catch (Throwable unknown) {
            return true;
        }
    }

    private static Variable[] parse(String meta) {
        if (meta.isEmpty()) {
            return new Variable[0];
        }
        String[] entries = meta.split(";");
        Variable[] variables = new Variable[entries.length];
        for (int i = 0; i < entries.length; i++) {
            String[] parts = entries[i].split("\\|");
            variables[i] = new Variable(parts[0], Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
        }
        return variables;
    }

    private static String render(Probe probe, String[] names, Object[] values) {
        StringBuilder text = new StringBuilder();
        if (probe.expressions.isEmpty()) {
            for (int i = 0; i < names.length; i++) {
                append(text, names[i], Masking.hidden(names[i]) ? Masking.MASK : ValueFormatter.formatFull(values[i]));
            }
            if (names.length == 0) {
                text.append("(no local variables visible)");
            }
        } else {
            for (ValuePath path : probe.paths) {
                append(text, path.text, path.hidden() ? Masking.MASK : ValueFormatter.formatFull(path.read(names, values)));
            }
        }
        if (probe.condition != null) {
            // show what the "only when" condition saw, unless the line already lists that value
            for (String[] seen : probe.condition.seen(names, values)) {
                boolean listed = false;
                for (String shownName : probe.expressions.isEmpty() ? names : probe.paths.stream().map(path -> path.text).toArray(String[]::new)) {
                    listed |= shownName.equals(seen[0]);
                }
                if (!listed) {
                    append(text, seen[0], seen[1]);
                }
            }
        }
        return text.toString();
    }

    private static void append(StringBuilder text, String name, String value) {
        if (text.length() > 0) {
            text.append("  ");
        }
        text.append(name).append('=').append(value);
    }

    /** Events recorded after the given sequence number, oldest first. */
    static List<Event> eventsAfter(long sequence) {
        List<Event> result = new ArrayList<>();
        synchronized (EVENTS) {
            for (Event event : EVENTS) {
                if (event.sequence > sequence) {
                    result.add(event);
                }
            }
        }
        return result;
    }

    private static void record(Event event) {
        synchronized (EVENTS) {
            event.sequence = ++lastSequence;
            if (EVENTS.size() == MAX_EVENTS) {
                EVENTS.removeFirst();
            }
            EVENTS.addLast(event);
        }
    }

    static List<Event> events() {
        synchronized (EVENTS) {
            return new ArrayList<>(EVENTS);
        }
    }

    /** Restores the original bytecode once a probe has used up its hits or lifetime. */
    private static void removeCodeLater(Probe probe) {
        if (!CLEANED_UP.add(probe.id)) {
            return;
        }
        Thread cleaner = new Thread(() -> {
            try {
                retransform(probe.className);
            } catch (Exception failure) {
                System.err.println("[lupa] could not remove expired probe " + probe.id + ": " + failure.getMessage());
            }
        }, "lupa-cleanup");
        cleaner.setDaemon(true);
        cleaner.start();
    }

    private static final String[] NOT_THE_APPLICATION = {
        "java.", "javax.", "jakarta.", "jdk.", "sun.", "com.sun.", "dev.lupa.", "org.springframework.", "org.hibernate.",
        "org.apache.", "com.fasterxml.", "org.slf4j.", "ch.qos.", "io.netty.", "io.micrometer.", "com.zaxxer.",
        "org.postgresql.", "com.mysql.", "oracle.", "org.jboss.", "org.aspectj.", "net.bytebuddy.", "org.yaml.",
        "com.google.", "reactor.", "kotlin.", "kotlinx.", "org.thymeleaf.", "org.objectweb.", "io.lettuce.",
        "org.eclipse.", "io.undertow.", "org.xnio.", "com.github.", "org.bouncycastle.", "software.amazon.",
        "com.amazonaws.", "org.flywaydb.", "liquibase.", "io.swagger.", "org.springdoc.", "org.mapstruct.",
        "org.antlr.", "antlr.", "org.glassfish.", "io.jsonwebtoken.", "org.json.", "io.smallrye.", "okhttp3.", "okio.",
        "org.junit.", "org.mockito.", "org.w3c.", "org.xml.", "jnr.", "org.codehaus.", "groovy.", "scala."
    };

    static Map<String, Object> outline(String className) {
        Instrumentation inst = instrumentation;
        return inst == null ? dev.lupa.protocol.Json.object("class", className, "error", "the agent is not ready")
                : ClassOutline.of(inst, className);
    }

    /** Names of loaded classes that look like the application's own, without proxies and lambdas. At most 5,000. */
    static List<String> applicationClassNames() {
        List<String> names = new ArrayList<>();
        Instrumentation inst = instrumentation;
        if (inst == null) {
            return names;
        }
        for (Class<?> loaded : inst.getAllLoadedClasses()) {
            String name = loaded.getName();
            if (loaded.getClassLoader() == null || loaded.isArray() || loaded.isSynthetic() || loaded.isHidden()
                    || name.contains("$$") || name.contains("$Proxy") || name.contains("Lambda") || name.indexOf('/') >= 0
                    || name.indexOf('.') < 0) {
                continue;
            }
            boolean library = false;
            for (String prefix : NOT_THE_APPLICATION) {
                if (name.startsWith(prefix)) {
                    library = true;
                    break;
                }
            }
            if (!library && names.size() < 5000) {
                names.add(name);
            }
        }
        java.util.Collections.sort(names);
        return names;
    }

    /**
     * Applies probes to a class that was still loading when the transformer saw it. The class shows
     * up in the JVM's list a moment later, so this retries briefly on a background thread.
     */
    static void retransformLater(String className) {
        if (!RETRANSFORM_QUEUED.add(className)) {
            return;
        }
        Thread worker = new Thread(() -> {
            try {
                for (int attempt = 0; attempt < 50; attempt++) {
                    Thread.sleep(100);
                    if (retransform(className) > 0) {
                        return;
                    }
                }
            } catch (Exception failure) {
                ProbeRegistry current = registry;
                if (current != null) {
                    for (Probe probe : current.activeFor(className)) {
                        probe.status(Probe.Status.FAILED, failure.getMessage());
                    }
                }
            } finally {
                RETRANSFORM_QUEUED.remove(className);
            }
        }, "lupa-apply");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * Re-runs the transformer for every loaded class with this name.
     * Returns the number of classes found, or throws if the JVM rejected the new bytecode.
     */
    static int retransform(String className) throws Exception {
        Instrumentation inst = instrumentation;
        if (inst == null) {
            return 0;
        }
        // Watches that are new in this class: afterwards they are told if their method was already running.
        ProbeRegistry current = registry;
        List<Probe> fresh = new ArrayList<>();
        for (Probe probe : current == null ? List.<Probe>of() : current.activeFor(className)) {
            if (!probe.settled() && !probe.internal && probe.kind == Probe.Kind.LINE) {
                fresh.add(probe);
            }
        }
        java.util.Collection<StackTraceElement[]> before = fresh.isEmpty() ? List.of() : Thread.getAllStackTraces().values();
        int count = 0;
        for (Class<?> loaded : inst.getAllLoadedClasses()) {
            if (loaded.getName().equals(className) && inst.isModifiableClass(loaded)) {
                try {
                    inst.retransformClasses(loaded);
                } catch (Throwable rejected) {
                    throw new Exception("the JVM rejected the instrumented class: " + rejected, rejected);
                }
                count++;
            }
        }
        for (Probe probe : fresh) {
            probe.checkRunning(before);
        }
        return count;
    }

    /** One captured variable and the source lines on which it holds a meaningful value. */
    private static final class Variable {
        final String name;
        final int firstLine;
        final int lastLine;

        Variable(String name, int firstLine, int lastLine) {
            this.name = name;
            this.firstLine = firstLine;
            this.lastLine = lastLine;
        }
    }

    /** The exception a thread is currently reporting, so that its frames are grouped under one hit. */
    private static final class InFlight {
        final WeakReference<Throwable> exception;
        final Map<String, Integer> seen = new HashMap<>();
        final long run = RUNS.incrementAndGet();

        InFlight(Throwable exception) {
            this.exception = new WeakReference<>(exception);
        }
    }

    static final class Event {
        long sequence; // position in this agent's event stream, set when the event is recorded
        final String time;
        final String probeId;
        final String location;
        final String text;
        final long run; // captures with the same number belong together; 0 when that is not known

        Event(String time, String probeId, String location, String text, long run) {
            this.time = time;
            this.probeId = probeId;
            this.location = location;
            this.text = text;
            this.run = run;
        }
    }

    /** One call of a method that a block watch covers. Only the thread that runs the call uses it. */
    private static final class Call {
        private final String place;
        private long run;

        Call(String place) {
            this.place = place;
        }

        private boolean isLambda() {
            return place != null && place.startsWith(">");
        }

        void reached(boolean begins) {
            if (begins) {
                run = 0;
            }
            if (place != null && !isLambda()) {
                LAST_CALLS.get().put(place, this);
            }
        }

        /** The number of this pass through the block. A lambda has the number of the call that is running it. */
        long run(String className) {
            if (run == 0) {
                Call outer = isLambda() ? LAST_CALLS.get().get(place.substring(1)) : null;
                run = outer != null && isRunning(className, place.substring(place.indexOf('@') + 1))
                        ? outer.run(className) : RUNS.incrementAndGet();
            }
            return run;
        }

        /** A lambda may also run later or on another thread. Then nothing says which call it came from. */
        private static boolean isRunning(String className, String methodName) {
            return STACK.walk(frames -> frames.anyMatch(frame ->
                    frame.getMethodName().equals(methodName) && frame.getClassName().equals(className)));
        }
    }

    /** Threads of a pool live long, so what they remember has an end. */
    private static final class LastCalls extends LinkedHashMap<String, Call> {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Call> eldest) {
            return size() > 64;
        }
    }
}
