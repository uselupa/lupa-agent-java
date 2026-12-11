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
        for (Probe probe : activeFor(className)) {
            if (probe.kind == Probe.Kind.EXCEPTION) {
                return probe;
            }
        }
        return null;
    }
}
