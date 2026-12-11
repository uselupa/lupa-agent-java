package dev.lupa.agent;

import java.io.File;
import java.lang.instrument.Instrumentation;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Stress check: puts an exception watch on every class of the given jars, through the same path
 * the agent uses in production, and counts how many the JVM accepts. Nothing in the jars is run;
 * classes are loaded without being initialized and then retransformed, which makes the JVM verify
 * the instrumented bytecode.
 *
 * <pre>
 * java -javaagent:lupa-stress.jar -cp lupa-stress.jar dev.lupa.agent.StressCheck some.jar more.jar ...
 * </pre>
 */
public final class StressCheck {

    private static Instrumentation instrumentation;

    private StressCheck() {
    }

    /** Initializes the untouched class to find out whether it can be linked at all. Used for rejected classes only. */
    private static boolean linkable(Class<?> type) {
        try {
            Class.forName(type.getName(), true, type.getClassLoader());
            return true;
        } catch (LinkageError notLinkable) {
            return notLinkable instanceof ExceptionInInitializerError;
        } catch (Throwable other) {
            return true;
        }
    }

    public static void premain(String args, Instrumentation inst) {
        instrumentation = inst;
    }

    public static void main(String[] args) throws Exception {
        if (instrumentation == null || args.length == 0) {
            System.err.println("usage: java -javaagent:lupa-stress.jar -cp lupa-stress.jar "
                    + StressCheck.class.getName() + " <jar>...");
            System.exit(2);
        }
        List<URL> urls = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (String path : args) {
            File file = new File(path);
            urls.add(file.toURI().toURL());
            try (JarFile jar = new JarFile(file)) {
                for (Enumeration<JarEntry> entries = jar.entries(); entries.hasMoreElements(); ) {
                    String entry = entries.nextElement().getName();
                    if (entry.endsWith(".class") && !entry.startsWith("META-INF/") && !entry.endsWith("module-info.class")) {
                        names.add(entry.substring(0, entry.length() - ".class".length()).replace('/', '.'));
                    }
                }
            }
        }
        ClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader());
        ProbeRegistry registry = new ProbeRegistry();
        instrumentation.addTransformer(new ProbeTransformer(registry), true);
        LupaRuntime.init(registry, instrumentation, false);

        int accepted = 0;
        int methods = 0;
        int notLoadable = 0;
        int nothingToWatch = 0;
        int notLinkable = 0;
        int checked = 0;
        int restored = 0;
        Map<String, Integer> failures = new TreeMap<>();
        List<String> examples = new ArrayList<>();
        long started = System.currentTimeMillis();
        for (String name : names) {
            Class<?> type;
            try {
                type = Class.forName(name, false, loader);
            } catch (Throwable missingDependency) {
                notLoadable++;
                continue;
            }
            Probe probe = registry.create(Probe.Kind.EXCEPTION, name, 0, List.of(), null, 1, 10, 600);
            String problem = null;
            try {
                instrumentation.retransformClasses(type);
                if (probe.status() == Probe.Status.ACTIVE) {
                    accepted++;
                    methods += Integer.parseInt(probe.note().replaceAll("\\D+(\\d+).*", "$1"));
                } else if (probe.note().contains("no methods with code")) {
                    nothingToWatch++;
                } else {
                    problem = probe.status() + " " + probe.note();
                }
            } catch (Throwable rejected) {
                problem = String.valueOf(rejected);
            }
            if (problem != null && problem.contains("invalid class") && !linkable(type)) {
                // The JVM links the original class before it accepts a new version. A class whose own
                // dependencies are missing fails there, whatever the new version looks like.
                notLinkable++;
                problem = null;
            }
            if (problem != null) {
                String kind = problem.replaceAll("\\s+", " ");
                kind = kind.length() > 90 ? kind.substring(0, 90) : kind;
                failures.merge(kind.replaceAll("[\\w.$/]*" + java.util.regex.Pattern.quote(name.replace('.', '/')) + "[\\w.$/]*", "<class>"), 1, Integer::sum);
                if (examples.size() < 15) {
                    examples.add(name + " -> " + problem.replaceAll("\\s+", " "));
                }
            }
            registry.remove(probe.id);
            if (probe.status() == Probe.Status.ACTIVE && ++checked % 20 == 0) {
                try {
                    instrumentation.retransformClasses(type); // back to the original, as removing a watch does
                    restored++;
                } catch (Throwable notRestored) {
                    failures.merge("could not restore the original: " + notRestored, 1, Integer::sum);
                }
            }
        }
        int failed = 0;
        for (int count : failures.values()) {
            failed += count;
        }
        System.out.println("classes in jars:      " + names.size());
        System.out.println("could not be loaded:  " + notLoadable + " (missing optional dependencies)");
        System.out.println("original not linkable: " + notLinkable + " (the class itself cannot be used in this JVM)");
        System.out.println("nothing to watch:     " + nothingToWatch + " (interfaces, annotations, constructor-only classes)");
        System.out.println("accepted by the JVM:  " + accepted + " classes, " + methods + " methods");
        System.out.println("restored to original: " + restored + " (every 20th accepted class, as removing a watch does)");
        System.out.println("failed:               " + failed);
        System.out.println("seconds:              " + (System.currentTimeMillis() - started) / 1000);
        for (Map.Entry<String, Integer> failure : failures.entrySet()) {
            System.out.println("  " + failure.getValue() + " x " + failure.getKey());
        }
        for (String example : examples) {
            System.out.println("  e.g. " + (example.length() > 400 ? example.substring(0, 400) : example));
        }
        System.exit(failed == 0 ? 0 : 1);
    }
}
