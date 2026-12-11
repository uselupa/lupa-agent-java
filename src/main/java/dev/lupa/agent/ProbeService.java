package dev.lupa.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Creates and removes probes. Every request goes through here, whether it arrives on the local
 * control endpoint or from a Lupa server, so the same checks and limits always apply.
 */
final class ProbeService {

    private static final Pattern CLASS_NAME = Pattern.compile("[A-Za-z_$][\\w$]*(\\.[A-Za-z_$][\\w$]*)*");
    private static final Pattern JDK_CLASS = Pattern.compile("(java|javax|jdk|sun|com\\.sun)\\..*");
    private static final int DEFAULT_MAX_HITS = 50;
    private static final int DEFAULT_EXCEPTION_HITS = 20;
    private static final int DEFAULT_BLOCK_HITS = 300;
    static final int MAX_BLOCK_LINES = 60;
    private static final int LIMIT_MAX_HITS = 1000;
    private static final int DEFAULT_TTL_SECONDS = 600;
    private static final int LIMIT_TTL_SECONDS = 3600;
    private static final int DEFAULT_PER_SECOND = 10;
    private static final int LIMIT_PER_SECOND = 100;

    private final ProbeRegistry registry;

    ProbeService(ProbeRegistry registry) {
        this.registry = registry;
    }

    /** A request that was refused, with the HTTP status that describes why. */
    static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;
        final int status;

        Refused(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    /**
     * Validates the request, registers the probe and applies it to the class. The returned probe is
     * ACTIVE, PENDING (class not loaded yet), LINE_NOT_FOUND or FAILED (the JVM kept the original class).
     * A null maxHits, ttl or perSecond means the default; a null or blank condition means none.
     */
    Probe create(String kindText, String className, int line, List<String> rawExpressions, Integer maxHits, Integer ttl,
                 String when, Integer perSecond) throws Refused {
        return create(kindText, className, line, 0, rawExpressions, maxHits, ttl, when, perSecond);
    }

    /** As above; an endLine after line makes it a block watch that reports at every line of the block. */
    Probe create(String kindText, String className, int line, int endLine, List<String> rawExpressions, Integer maxHits,
                 Integer ttl, String when, Integer perSecond) throws Refused {
        if (className == null || !CLASS_NAME.matcher(className).matches()) {
            throw new Refused(400, "'class' must be a fully qualified class name");
        }
        if (JDK_CLASS.matcher(className).matches()) {
            // The JVM does not verify its own classes, so a rejected change could not be caught there.
            throw new Refused(400, "JDK classes cannot be instrumented");
        }
        String kindName = kindText == null ? "line" : kindText;
        if (!"line".equals(kindName) && !"exception".equals(kindName)) {
            throw new Refused(400, "'kind' must be 'line' or 'exception'");
        }
        Probe.Kind kind = "exception".equals(kindName) ? Probe.Kind.EXCEPTION : Probe.Kind.LINE;
        if (kind == Probe.Kind.LINE && line < 1) {
            throw new Refused(400, "'line' must be a positive line number");
        }
        if (kind == Probe.Kind.EXCEPTION) {
            Probe existing = registry.exceptionProbeFor(className);
            if (existing != null && existing.internal) {
                registry.remove(existing.id); // the agent's own watch gives way to the person's; it is restored by the retransform below
            } else if (existing != null) {
                throw new Refused(409, "exceptions of " + className + " are already being watched");
            }
        }
        List<ValuePath> expressions = new ArrayList<>();
        Condition condition = null;
        try {
            if (kind == Probe.Kind.LINE && rawExpressions != null) {
                for (String expression : rawExpressions) {
                    if (expression != null && !expression.isBlank()) {
                        expressions.add(ValuePath.parse(expression));
                    }
                }
            }
            if (when != null && !when.isBlank()) {
                if (kind == Probe.Kind.EXCEPTION) {
                    throw new Refused(400, "a condition applies to a line, not to an exception watch");
                }
                condition = Condition.parse(when);
            }
        } catch (IllegalArgumentException invalid) {
            throw new Refused(400, invalid.getMessage());
        }
        boolean block = kind == Probe.Kind.LINE && endLine > line;
        if (block && endLine - line > MAX_BLOCK_LINES) {
            throw new Refused(400, "a block can span at most " + MAX_BLOCK_LINES + " lines");
        }
        // One pass through a block reports once per line, so a block needs more room than a single line.
        int rate = clamp(perSecond == null ? (block ? LIMIT_PER_SECOND : DEFAULT_PER_SECOND) : perSecond, 1, LIMIT_PER_SECOND);
        int defaultHits = kind == Probe.Kind.EXCEPTION ? DEFAULT_EXCEPTION_HITS : block ? DEFAULT_BLOCK_HITS : DEFAULT_MAX_HITS;
        int hits = clamp(maxHits == null ? defaultHits : maxHits, 1, LIMIT_MAX_HITS);
        int lifetime = clamp(ttl == null ? DEFAULT_TTL_SECONDS : ttl, 1, LIMIT_TTL_SECONDS);

        Probe probe = registry.create(kind, className, kind == Probe.Kind.EXCEPTION ? 0 : line, expressions, condition,
                hits, rate, lifetime);
        probe.endLine = block ? endLine : 0;
        try {
            if (LupaRuntime.retransform(className) == 0) {
                probe.status(Probe.Status.PENDING, "class is not loaded yet; the probe applies when it loads");
            }
        } catch (Exception failure) {
            // Marking the probe FAILED excludes it from the transformer, so the class keeps its original code.
            probe.status(Probe.Status.FAILED, failure.getMessage());
        }
        return probe;
    }

    /** Removes a probe and restores the original bytecode. Returns false if there is no such probe. */
    boolean remove(String id) throws Exception {
        Probe probe = registry.remove(id);
        if (probe == null) {
            return false;
        }
        LupaRuntime.retransform(probe.className);
        return true;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
