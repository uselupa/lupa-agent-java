package dev.lupa.agent;

import java.lang.instrument.Instrumentation;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Traces one request on demand. The server hands the agent a command ("trace the next GET /orders/{id}"); the agent
 * then changes the application's own classes so that, for that one request on that one thread, each method call (the tree)
 * or each line of one method with its variables (the lines) is recorded. When the request has been served, or the command
 * has run out, the classes are put back as they were. Nothing is recorded for any other request.
 */
final class Trace {

    static final int MAX_NODES = 3000;
    static final int MAX_LINES = 2000;
    static final int MAX_CLASSES = 400;
    static final int MAX_DEPTH = 60;

    /** What the server asked for. */
    static final class Command {
        final String id;
        final String endpoint;
        final String mode;
        final String className;
        final int from;
        final int to;
        final long expiresAt;
        final AtomicBoolean claimed = new AtomicBoolean();
        final List<Probe> probes = new ArrayList<>();

        Command(String id, String endpoint, String mode, String className, int from, int to, long expiresAt) {
            this.id = id;
            this.endpoint = endpoint;
            this.mode = mode;
            this.className = className;
            this.from = from;
            this.to = to;
            this.expiresAt = expiresAt;
        }
    }

    /** The trace of one request, filled in by the thread that serves it. */
    static final class Run {
        final Command command;
        final long startNanos = System.nanoTime();
        final List<Object> nodes = new ArrayList<>();
        final List<Object> lines = new ArrayList<>();
        final int[] open = new int[MAX_DEPTH + 2];
        int depth;
        int skipped;
        boolean truncated;

        Run(Command command) {
            this.command = command;
        }

        long at() {
            return Math.max(0, (System.nanoTime() - startNanos) / 1_000_000);
        }
    }

    static volatile Command armed;
    static final ThreadLocal<Run> RUN = new ThreadLocal<>();

    private Trace() {
    }

    // ---- the command from the server

    @SuppressWarnings("unchecked")
    static synchronized void apply(Object sent) {
        Command now = armed;
        if (!(sent instanceof Map) || ((Map<String, Object>) sent).isEmpty()) {
            if (now != null && !now.claimed.get()) {
                disarm(now);
            }
            return;
        }
        Map<String, Object> wanted = (Map<String, Object>) sent;
        String id = String.valueOf(wanted.get("id"));
        if (now != null && now.id.equals(id)) {
            return;
        }
        if (now != null) {
            disarm(now);
        }
        long expires;
        try {
            expires = java.time.Instant.parse(String.valueOf(wanted.get("expiresAt"))).toEpochMilli();
        } catch (RuntimeException invalid) {
            expires = System.currentTimeMillis() + 120_000;
        }
        String mode = "lines".equals(wanted.get("mode")) ? "lines" : "tree";
        Command command = new Command(id, String.valueOf(wanted.get("endpoint")), mode, String.valueOf(wanted.getOrDefault("class", "")),
                wanted.get("from") instanceof Number ? ((Number) wanted.get("from")).intValue() : 0,
                wanted.get("to") instanceof Number ? ((Number) wanted.get("to")).intValue() : 0, expires);
        arm(command);
    }

    private static void arm(Command command) {
        ProbeRegistry registry = LupaRuntime.registryInUse();
        Instrumentation instrumentation = LupaRuntime.instrumentationInUse();
        if (registry == null || instrumentation == null) {
            return;
        }
        armed = command;
        long ttl = Math.max(5, (command.expiresAt - System.currentTimeMillis()) / 1000 + 30);
        List<String> names = new ArrayList<>();
        if ("lines".equals(command.mode)) {
            names.add(command.className);
        } else {
            names = applicationClasses(instrumentation);
        }
        for (String name : names) {
            Probe probe = "lines".equals(command.mode)
                    ? registry.createTraceLines(name, command.from, command.to, ttl)
                    : registry.createTraceTree(name, ttl);
            if (probe != null) {
                command.probes.add(probe);
            }
        }
        for (Probe probe : new ArrayList<>(command.probes)) {
            try {
                if (LupaRuntime.retransform(probe.className) == 0) {
                    probe.status(Probe.Status.PENDING, "class is not loaded yet");
                }
            } catch (Exception rejected) {
                probe.status(Probe.Status.FAILED, rejected.getMessage());
            }
        }
    }

    private static void disarm(Command command) {
        if (armed == command) {
            armed = null;
        }
        ProbeRegistry registry = LupaRuntime.registryInUse();
        if (registry == null) {
            return;
        }
        List<Probe> probes = new ArrayList<>(command.probes);
        command.probes.clear();
        for (Probe probe : probes) {
            registry.remove(probe.id);
        }
        Thread cleaner = new Thread(() -> {
            for (Probe probe : probes) {
                try {
                    LupaRuntime.retransform(probe.className);
                } catch (Exception failure) {
                    System.err.println("[lupa] could not remove the trace from " + probe.className + ": " + failure.getMessage());
                }
            }
        }, "lupa-trace-cleanup");
        cleaner.setDaemon(true);
        cleaner.start();
    }

    /** The classes of the application itself: not the JDK, not frameworks, and where that can be told, not libraries. */
    private static List<String> applicationClasses(Instrumentation instrumentation) {
        List<String> own = new ArrayList<>();
        List<String> any = new ArrayList<>();
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            String name = loaded.getName();
            if (loaded.isInterface() || loaded.isArray() || loaded.isAnnotation() || loaded.isEnum() || !instrumentation.isModifiableClass(loaded)
                    || !AutoErrors.application(name) || name.startsWith("jdk.") || loaded.getClassLoader() == null) {
                continue;
            }
            any.add(name);
            if (ownCode(loaded)) {
                own.add(name);
            }
        }
        List<String> chosen = own.isEmpty() ? any : own;
        return chosen.size() > MAX_CLASSES ? chosen.subList(0, MAX_CLASSES) : chosen;
    }

    private static boolean ownCode(Class<?> type) {
        try {
            CodeSource source = type.getProtectionDomain().getCodeSource();
            if (source == null || source.getLocation() == null) {
                return false;
            }
            String where = source.getLocation().toString();
            return where.endsWith("/") || where.contains("BOOT-INF/classes") || where.contains("WEB-INF/classes");
        } catch (Throwable unknown) {
            return false;
        }
    }

    // ---- one request

    /** Called when a request starts: this thread takes the trace if the request is the one asked for. */
    static Run claim(String method, String path) {
        Command command = armed;
        if (command == null || System.currentTimeMillis() > command.expiresAt || !command.endpoint.equals(shape(method, path))) {
            return null;
        }
        if (!command.claimed.compareAndSet(false, true)) {
            return null;
        }
        Run run = new Run(command);
        RUN.set(run);
        return run;
    }

    /** Called when the request is done: the trace as it goes to the server, and the classes are put back. */
    static Map<String, Object> finish(Run run) {
        RUN.remove();
        if (run == null) {
            return null;
        }
        Map<String, Object> trace = new java.util.LinkedHashMap<>();
        trace.put("id", run.command.id);
        trace.put("mode", run.command.mode);
        trace.put("endpoint", run.command.endpoint);
        List<Object> nodes = new ArrayList<>();
        for (Object node : run.nodes) {
            nodes.add(java.util.Arrays.asList((Object[]) node));
        }
        List<Object> lines = new ArrayList<>();
        for (Object line : run.lines) {
            lines.add(java.util.Arrays.asList((Object[]) line));
        }
        trace.put("nodes", nodes);
        trace.put("lines", lines);
        if (run.truncated) {
            trace.put("truncated", true);
        }
        synchronized (Trace.class) {
            disarm(run.command);
        }
        return trace;
    }

    /** A method was entered. */
    static void enter(String className, String method, int from, int to) {
        Run run = RUN.get();
        if (run == null) {
            return;
        }
        if (run.depth >= MAX_DEPTH || run.nodes.size() >= MAX_NODES) {
            run.skipped++;
            run.truncated = true;
            return;
        }
        run.open[run.depth] = run.nodes.size();
        run.nodes.add(new Object[]{run.depth, className, method, from, to, run.at(), -1L});
        run.depth++;
    }

    /** The method that was entered last has returned or thrown. */
    static void exit() {
        Run run = RUN.get();
        if (run == null) {
            return;
        }
        if (run.skipped > 0) {
            run.skipped--;
            return;
        }
        if (run.depth > 0) {
            run.depth--;
            Object[] node = (Object[]) run.nodes.get(run.open[run.depth]);
            node[6] = run.at() - (Long) node[5];
        }
    }

    /** A line of the traced method ran, with its variables. */
    static void line(Probe probe, int line, String[] names, Object[] values) {
        Run run = RUN.get();
        if (run == null) {
            return;
        }
        if (run.lines.size() >= MAX_LINES) {
            run.truncated = true;
            return;
        }
        List<Object> variables = new ArrayList<>();
        for (int i = 0; i < names.length && variables.size() < 30; i++) {
            String shown = Masking.hidden(names[i]) ? Masking.MASK : Masking.scrub(RequestHook.clip(ValueFormatter.format(values[i]), 300));
            variables.add(List.of(names[i], shown));
        }
        run.lines.add(new Object[]{run.at(), probe.className, line, variables});
    }

    /** The shape of an endpoint, as the server names it: the path with numbers and UUIDs replaced by {id}. */
    static String shape(String method, String path) {
        String shape = String.valueOf(path).replaceAll("/[0-9]+(?=/|$)", "/{id}")
                .replaceAll("/[0-9a-fA-F]{8}-[0-9a-fA-F-]{27}(?=/|$)", "/{id}");
        return method + " " + shape;
    }
}
