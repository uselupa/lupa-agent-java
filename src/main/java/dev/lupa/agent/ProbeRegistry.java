package dev.lupa.agent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Thread-safe store of the probes currently requested. */
public final class ProbeRegistry {

    private final Map<String, Probe> probes = new ConcurrentHashMap<>();
    private final AtomicInteger sequence = new AtomicInteger();

    public Probe create(Probe.Kind kind, String className, int line, List<ValuePath> paths, Condition condition,
                        int maxHits, int maxPerSecond, long ttlSeconds) {
        String id = Integer.toString(sequence.incrementAndGet());
        Probe probe = new Probe(id, kind, className, line, paths, condition, maxHits, maxPerSecond, ttlSeconds);
        probes.put(id, probe);
        return probe;
    }

    public Probe get(String id) { return probes.get(id); }

    public Probe remove(String id) { return probes.remove(id); }

    public Collection<Probe> all() { return new ArrayList<>(probes.values()); }

    /** Probes that still need bytecode in the given class. Expired and failed probes are left out so their code is dropped. */
    public List<Probe> activeFor(String className) {
        List<Probe> result = new ArrayList<>();
        for (Probe probe : probes.values()) {
            if (probe.className.equals(className) && probe.status() != Probe.Status.EXPIRED
                    && probe.status() != Probe.Status.FAILED) {
                result.add(probe);
            }
        }
        return result;
    }

    /** The exception probe currently watching the given class, or null. */
    public Probe exceptionProbeFor(String className) {
        Probe internal = null;
        for (Probe probe : activeFor(className)) {
            if (probe.kind == Probe.Kind.EXCEPTION) {
                if (!probe.internal) {
                    return probe;
                }
                internal = probe;
            }
        }
        return internal;
    }

    /** Watches a class for exceptions on the agent's own account. Returns the probe, or null if the class already has one. */
    public Probe createInternalExceptionProbe(String className) {
        if (exceptionProbeFor(className) != null) {
            return null;
        }
        String id = "auto-" + sequence.incrementAndGet();
        Probe probe = new Probe(id, Probe.Kind.EXCEPTION, className, 0, List.of(), null, Integer.MAX_VALUE, 1000, 30L * 24 * 3600);
        probe.internal = true;
        probes.put(id, probe);
        return probe;
    }

    /** A trace of every method call in a class, for one request. */
    public Probe createTraceTree(String className, long ttlSeconds) {
        String id = "trace-" + sequence.incrementAndGet();
        Probe probe = new Probe(id, Probe.Kind.TRACE, className, 0, List.of(), null, Integer.MAX_VALUE, 1000, ttlSeconds);
        probe.internal = true;
        probes.put(id, probe);
        return probe;
    }

    /** A trace of every line of a block, with the variables, for one request. */
    public Probe createTraceLines(String className, int from, int to, long ttlSeconds) {
        String id = "trace-" + sequence.incrementAndGet();
        Probe probe = new Probe(id, Probe.Kind.LINE, className, from, List.of(), null, Integer.MAX_VALUE, 1_000_000, ttlSeconds);
        probe.endLine = to;
        probe.internal = true;
        probe.trace = true;
        probes.put(id, probe);
        return probe;
    }
}
