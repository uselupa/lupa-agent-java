package dev.lupa.agent;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A single request to capture values. A {@code LINE} probe reads expressions at one source line;
 * an {@code EXCEPTION} probe captures the variables of every method of the class that an
 * exception passes through.
 */
public final class Probe {

    public enum Kind { LINE, EXCEPTION, TRACE }

    public enum Status { PENDING, ACTIVE, LINE_NOT_FOUND, FAILED, EXPIRED }

    public final String id;
    public final Kind kind;
    public final String className;
    public final int line;
    /** Last line of a block watch; 0 for a watch on one line. */
    volatile int endLine;
    /** Dotted field paths such as "order.total" or "this.count". Empty means "all local variables". */
    public final List<String> expressions;
    public final int maxHits;
    /** Hits reported per second at most; the rest are skipped without using up the hit budget. */
    public final int maxPerSecond;
    /** Parsed forms of the expressions, and the optional "only when" condition. */
    final List<ValuePath> paths;
    final Condition condition;
    public final long expiresAtMillis;
    /** Set for probes the agent made by itself to attach values to failed requests; the server never hears of them. */
    volatile boolean internal;
    /** Set for the lines of a method that a trace records for one request; the hits go to that request, not to the server. */
    volatile boolean trace;
    /** Stands for the code the probe is placed on, see {@link CodeMark}. Empty until it is placed. */
    volatile String code = "";

    private final AtomicInteger hits = new AtomicInteger();
    private final AtomicInteger skipped = new AtomicInteger();
    private long currentSecond;
    private int reportedThisSecond;
    private volatile Status status = Status.PENDING;
    private volatile String note = "";
    /** A hint about why nothing is captured, for example a condition that can never match; shown with the note. */
    private volatile String warning = "";
    /** Said while nothing is captured: the watched method was already running when the watch was set. */
    private volatile String alreadyRunning = "";
    private volatile boolean settled;
    private static final java.util.concurrent.atomic.AtomicLong CREATED = new java.util.concurrent.atomic.AtomicLong();
    /** Watches in the order they were made. */
    final long created = CREATED.incrementAndGet();
    private final java.util.Set<Place> methods = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public Probe(String id, Kind kind, String className, int line, List<ValuePath> paths, Condition condition,
                 int maxHits, int maxPerSecond, long ttlSeconds) {
        this.id = id;
        this.kind = kind;
        this.className = className;
        this.line = line;
        this.paths = List.copyOf(paths);
        this.condition = condition;
        this.maxPerSecond = maxPerSecond;
        List<String> texts = new java.util.ArrayList<>();
        for (ValuePath path : paths) {
            texts.add(path.text);
        }
        this.expressions = List.copyOf(texts);
        this.maxHits = maxHits;
        this.expiresAtMillis = System.currentTimeMillis() + ttlSeconds * 1000L;
    }

    /** Returns true if this hit may be reported; false once the hit budget or lifetime is used up. */
    synchronized boolean tryHit() {
        if (status == Status.EXPIRED) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now > expiresAtMillis) {
            status = Status.EXPIRED;
            return false;
        }
        long second = now / 1000;
        if (second != currentSecond) {
            currentSecond = second;
            reportedThisSecond = 0;
        }
        if (reportedThisSecond >= maxPerSecond) {
            skipped.incrementAndGet(); // too fast: left out, and the probe stays alive
            return false;
        }
        if (hits.incrementAndGet() > maxHits) {
            status = Status.EXPIRED;
            return false;
        }
        reportedThisSecond++;
        return true;
    }

    /** Hits left out because they came faster than the per-second limit. */
    public int skipped() { return skipped.get(); }

    public int hits() { return Math.min(hits.get(), maxHits); }
    public Status status() { return status; }
    public String note() {
        StringBuilder text = new StringBuilder(note);
        for (String more : new String[] {warning, hits.get() == 0 ? alreadyRunning : ""}) {
            if (!more.isEmpty()) {
                text.append(text.length() == 0 ? "" : "; ").append(more);
            }
        }
        return text.toString();
    }

    /** Remembers a method that holds a watched line, with its first and last source line. */
    void placedIn(String method, int[] lines) {
        if (lines != null) {
            methods.add(new Place(method, lines[0], lines[1]));
        }
    }

    /**
     * Called once, when the watch is in place, with the stacks as they were just before. The JVM goes on running
     * the old code in a call that has already started, so a watch inside a loop that never ends would stay silent
     * for ever. This cannot be changed from outside, but it can be said.
     */
    void checkRunning(java.util.Collection<StackTraceElement[]> stacks) {
        if (settled || status != Status.ACTIVE || kind != Kind.LINE) {
            return;
        }
        settled = true;
        for (StackTraceElement[] stack : stacks) {
            for (StackTraceElement frame : stack) {
                for (Place place : methods) {
                    if (frame.getClassName().equals(className) && frame.getMethodName().equals(place.method)
                            && frame.getLineNumber() >= place.first && frame.getLineNumber() <= place.last) {
                        alreadyRunning = "the method " + place.method + " is running now; the watch starts at its next call";
                        return;
                    }
                }
            }
        }
    }

    boolean settled() { return settled; }

    /** A method that holds a watched line. */
    private static final class Place {
        final String method;
        final int first;
        final int last;

        Place(String method, int first, int last) {
            this.method = method;
            this.first = first;
            this.last = last;
        }
    }

    boolean hasWarning() { return !warning.isEmpty(); }

    void warn(String text) { this.warning = text; }

    void status(Status newStatus, String newNote) {
        if (status != Status.EXPIRED) {
            this.status = newStatus;
            this.note = newNote == null ? "" : newNote;
        }
    }

    public String location() {
        return kind == Kind.EXCEPTION ? simpleName(className) + " (exceptions)" : simpleName(className) + ":" + line;
    }

    /** Where a hit happened: the line that actually ran, which in a block is not the first one. */
    public String locationAt(int actualLine) {
        return actualLine > 0 ? simpleName(className) + ":" + actualLine : location();
    }

    static String simpleName(String className) {
        int dot = className.lastIndexOf('.');
        return dot < 0 ? className : className.substring(dot + 1);
    }
}
