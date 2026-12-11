package dev.lupa.agent;

/** What the changed classes call while a request is being traced. */
public final class TraceHook {

    private TraceHook() {
    }

    public static void enter(String className, String method, int from, int to) {
        try {
            Trace.enter(className, method, from, to);
        } catch (Throwable ignored) {
            // never in the way of the application
        }
    }

    public static void exit() {
        try {
            Trace.exit();
        } catch (Throwable ignored) {
            // never in the way of the application
        }
    }
}
