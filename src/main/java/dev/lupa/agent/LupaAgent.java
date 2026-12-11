package dev.lupa.agent;

import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.List;

/**
 * Java agent entry point. Works both at startup (-javaagent:lupa-agent.jar) and when attached
 * to a JVM that is already running (lupa attach &lt;pid&gt;).
 *
 * <p>Options, separated by commas: {@code port=7070}, {@code mask=iban:salary} (extra names whose
 * values are never shown), {@code show=id:status:total} (show only values with these names and mask
 * everything else), {@code pii=show} (do not scrub e-mail addresses and phone numbers by shape; they
 * are scrubbed by default) and {@code stderr=off} (keep captured values out of standard error).
 * {@code token=...} (or LUPA_LOCAL_TOKEN) makes the local control endpoint require that token.
 * To join a Lupa server: {@code server=http://host:7400}, {@code app=orders} and {@code key=...}
 * (or the LUPA_AGENT_KEY environment variable).
 */
public final class LupaAgent {

    static final int DEFAULT_PORT = 7070;
    private static boolean started;
    private static boolean linked;
    private static ProbeRegistry probes;
    private static Instrumentation instrumentationInUse;

    private LupaAgent() {
    }

    public static void premain(String args, Instrumentation instrumentation) {
        start(args, instrumentation);
    }

    public static void agentmain(String args, Instrumentation instrumentation) {
        start(args, instrumentation);
    }

    private static synchronized void start(String args, Instrumentation instrumentation) {
        if (started) {
            // Loaded a second time: the agent is here already. If this load names a server, as when
            // someone connects the program again from the web screen, join that server.
            String again = option(args, "server");
            System.err.println("[lupa] agent is already running in this JVM"
                    + (again == null ? "" : "; " + join(again, option(args, "app"), option(args, "key"))));
            return;
        }
        if (!instrumentation.isRetransformClassesSupported()) {
            System.err.println("[lupa] this JVM does not support class retransformation; agent disabled");
            return;
        }
        int port = parsePort(args);
        boolean print = !"off".equals(option(args, "stderr"));
        try {
            List<String> names = new ArrayList<>();
            String mask = option(args, "mask");
            if (mask != null) {
                for (String name : mask.split(":")) {
                    names.add(name);
                }
            }
            Masking.addNames(names);
            List<String> shown = new ArrayList<>();
            if (option(args, "show") != null) {
                for (String name : option(args, "show").split(":")) {
                    shown.add(name);
                }
            }
            Masking.showOnly(shown);
            Masking.scrubPersonal(!"show".equals(option(args, "pii")));
            ProbeRegistry registry = new ProbeRegistry();
            instrumentation.addTransformer(new ProbeTransformer(registry), true);
            LupaRuntime.init(registry, instrumentation, print);
            String localToken = option(args, "token") != null ? option(args, "token") : System.getenv("LUPA_LOCAL_TOKEN");
            // Several applications on one machine cannot share the local port. The one that finds it
            // taken still works through the Lupa server; only its own command-line endpoint is off.
            boolean local = true;
            try {
                new ControlServer(registry, port, localToken).start();
            } catch (java.net.BindException taken) {
                local = false;
            }
            String server = option(args, "server");
            if (option(args, "commit") != null) {
                ServerLink.declaredCommit = option(args, "commit");
            }
            probes = registry;
            instrumentationInUse = instrumentation;
            started = true;
            // Lets code inside the application (the Spring Boot starter) see that the agent is here.
            System.setProperty("lupa.agent", "ready");
            if (server != null) {
                String key = option(args, "key") != null ? option(args, "key") : System.getenv("LUPA_AGENT_KEY");
                link(server, option(args, "app") != null ? option(args, "app") : "app", key);
            }
            System.err.println("[lupa] agent ready, " + (local ? "control endpoint http://127.0.0.1:" + port
                    : "no local control endpoint because port " + port + " is in use (give this one port=<another> to have it)")
                    + (Masking.extraNames() > 0 ? ", " + Masking.extraNames() + " extra masked names" : "")
                    + (Masking.shownNames() > 0 ? ", showing only " + Masking.shownNames() + " listed names" : "")
                    + (localToken != null && !localToken.isBlank() ? ", token required" : "")
                    + (print ? "" : ", captured values are not printed (read them with: lupa events)"));
        } catch (Throwable failure) {
            // The application must start normally even if the agent cannot.
            System.err.println("[lupa] agent could not start: " + failure);
        }
    }

    /**
     * Connects an agent that was started without a server address to a Lupa server. Called by the
     * Spring Boot starter, which takes the address, application name and key from the application's
     * own configuration. Answers one sentence saying what happened.
     */
    public static synchronized String join(String server, String app, String key) {
        if (!started) {
            return "the Lupa agent is not running in this JVM";
        }
        if (linked) {
            return "already connected to a Lupa server";
        }
        if (server == null || server.isBlank()) {
            return "no server address was given";
        }
        String agentKey = key != null && !key.isBlank() ? key : System.getenv("LUPA_AGENT_KEY");
        link(server.trim(), app == null || app.isBlank() ? "app" : app.trim(), agentKey);
        return "connecting to " + server.trim();
    }

    /** Said by the link when the server has disconnected it, so that the program can be connected again. */
    static synchronized void unlinked() {
        linked = false;
    }

    private static void link(String server, String app, String key) {
        // The requests the application serves are kept by the server it joins, so watching them starts here.
        RequestTransformer.install(instrumentationInUse);
        JdbcTransformer.install(instrumentationInUse);
        HttpTransformer.install(instrumentationInUse);
        Thread link = new Thread(new ServerLink(probes, server, app, key), "lupa-server-link");
        link.setDaemon(true);
        link.start();
        linked = true;
    }

    private static String option(String args, String key) {
        if (args != null) {
            for (String part : args.split(",")) {
                if (part.trim().startsWith(key + "=")) {
                    return part.trim().substring(key.length() + 1).trim();
                }
            }
        }
        return null;
    }

    private static int parsePort(String args) {
        if (args != null) {
            for (String part : args.split(",")) {
                if (part.startsWith("port=")) {
                    try {
                        return Integer.parseInt(part.substring("port=".length()).trim());
                    } catch (NumberFormatException invalid) {
                        System.err.println("[lupa] ignoring invalid port in '" + part + "'");
                    }
                }
            }
        }
        return DEFAULT_PORT;
    }
}
