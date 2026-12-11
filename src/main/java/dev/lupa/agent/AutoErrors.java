package dev.lupa.agent;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Makes the values at an error available without anyone setting up a watch. When a request fails,
 * the application classes on the exception's stack get an exception watch of the agent's own, so
 * that the next failure that passes through them reports the variables of each method to the
 * request. The first failure has only its stack: the values of a method that has already returned
 * cannot be recovered.
 *
 * <p>Only application classes are watched: the JDK, web containers, frameworks and drivers are
 * left out, and at most {@link #MAX_CLASSES} classes are watched this way.
 */
final class AutoErrors {

    private static final int MAX_CLASSES = 80;
    private static final String[] FRAMEWORKS = {
        "java.", "javax.", "jakarta.", "jdk.", "sun.", "com.sun.", "org.springframework.", "org.apache.", "org.hibernate.",
        "org.eclipse.", "org.jboss.", "org.glassfish.", "org.slf4j.", "org.aspectj.", "org.objectweb.", "org.junit.",
        "ch.qos.", "io.netty.", "io.undertow.", "io.micrometer.", "io.opentelemetry.", "reactor.", "kotlin.", "kotlinx.", "scala.",
        "groovy.", "com.fasterxml.", "com.zaxxer.", "com.google.", "com.mysql.", "org.postgresql.", "oracle.", "org.h2.",
        "net.bytebuddy.", "dev.lupa.", "com.amazonaws.", "software.amazon.", "org.mariadb.", "com.microsoft.", "org.bson.", "com.mongodb.",
    };

    private static final Set<String> TRIED = ConcurrentHashMap.newKeySet();

    private AutoErrors() {
    }

    /** Starts watching the application classes on this exception's stack and on the stacks of its causes. */
    static void watch(Throwable failure) {
        try {
            ProbeRegistry registry = LupaRuntime.registryInUse();
            if (registry == null) {
                return;
            }
            int depth = 0;
            for (Throwable current = failure; current != null && depth < 6; current = current.getCause(), depth++) {
                for (StackTraceElement frame : current.getStackTrace()) {
                    String name = frame.getClassName();
                    if (!application(name) || TRIED.size() >= MAX_CLASSES || !TRIED.add(name)) {
                        continue;
                    }
                    Probe probe = registry.createInternalExceptionProbe(name);
                    if (probe == null) {
                        continue; // someone is already watching this class
                    }
                    try {
                        if (LupaRuntime.retransform(name) == 0) {
                            probe.status(Probe.Status.PENDING, "class is not loaded yet; the watch applies when it loads");
                        }
                    } catch (Exception unavailable) {
                        probe.status(Probe.Status.FAILED, unavailable.getMessage());
                    }
                }
            }
        } catch (Throwable ignored) {
            // the application's request must go on
        }
    }

    static boolean application(String className) {
        if (className.contains("$$") || className.contains("CGLIB") || className.contains("$Proxy") || className.startsWith("lambda$")) {
            return false;
        }
        for (String prefix : FRAMEWORKS) {
            if (className.startsWith(prefix)) {
                return false;
            }
        }
        return true;
    }
}
