package dev.lupa.agent;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import dev.lupa.protocol.Json;

/**
 * Keeps this agent in step with a Lupa server. The agent always calls the server, never the other
 * way round, so it works from inside a container or behind a firewall. Every two seconds it reports
 * the state of its server-managed probes and any new events, and receives the probes the server
 * wants for this application. Requests from the server pass through {@link ProbeService}, exactly
 * like requests on the local endpoint.
 */
final class ServerLink implements Runnable {

    private static final long INTERVAL_MILLIS = 2000;
    private static final int MAX_EVENTS_PER_SYNC = 200;
    private static final int MAX_SYNC_TEXT = 600_000;

    private final ProbeRegistry registry;
    private final ProbeService service;
    private final String syncUrl;
    private final String app;
    private final String key;
    private final String agentId = UUID.randomUUID().toString();
    private volatile boolean dismissed;
    private final Map<String, String> localByServerId = new HashMap<>();
    private final Map<String, String> refusedByServerId = new HashMap<>();
    private long sentSequence;
    private boolean connected;
    private int syncs;
    private int classesSent = -1;
    private final List<Object> outlines = new ArrayList<>(); // answers to the server's "describe this class"
    private boolean complained;

    /** The commit named in the agent's options, if any; set before the link starts. */
    static volatile String declaredCommit = "";
    private String foundCommit;
    private int commitSearches;

    /**
     * The commit the application was built from, so that people can tell whether the source they are
     * reading is the code that runs. Taken from the agent option commit=, the system property
     * lupa.commit or LUPA_COMMIT; otherwise from the git.properties file that the usual Git build
     * plugins put on the class path. An application still starting may not have its class loader
     * yet, so the file is looked for again on the first thirty calls.
     */
    private String commit() {
        if (foundCommit != null) {
            return foundCommit;
        }
        String named = !declaredCommit.isEmpty() ? declaredCommit
                : System.getProperty("lupa.commit") != null ? System.getProperty("lupa.commit")
                : System.getenv("LUPA_COMMIT") != null ? System.getenv("LUPA_COMMIT") : "";
        if (!named.isBlank()) {
            foundCommit = shortCommit(named);
            return foundCommit;
        }
        if (commitSearches++ >= 30) {
            foundCommit = "";
            return foundCommit;
        }
        java.util.Set<ClassLoader> loaders = new java.util.LinkedHashSet<>();
        loaders.add(ClassLoader.getSystemClassLoader());
        try {
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (thread.getContextClassLoader() != null) {
                    loaders.add(thread.getContextClassLoader());
                }
            }
        } catch (RuntimeException notAllowed) {
            // the system class loader alone will do
        }
        for (ClassLoader loader : loaders) {
            try (java.io.InputStream in = loader.getResourceAsStream("git.properties")) {
                if (in == null) {
                    continue;
                }
                java.util.Properties git = new java.util.Properties();
                git.load(in);
                String id = git.getProperty("git.commit.id.abbrev", git.getProperty("git.commit.id", git.getProperty("git.commit.id.full", "")));
                if (!id.isBlank()) {
                    foundCommit = shortCommit(id);
                    return foundCommit;
                }
            } catch (java.io.IOException | RuntimeException unreadable) {
                // try the next loader
            }
        }
        return "";
    }

    private static String shortCommit(String id) {
        String clean = id.trim().toLowerCase();
        return clean.matches("[0-9a-f]{7,40}") ? clean.substring(0, 7) : "";
    }

    ServerLink(ProbeRegistry registry, String serverUrl, String app, String key) {
        this.registry = registry;
        this.service = new ProbeService(registry);
        this.syncUrl = (serverUrl.endsWith("/") ? serverUrl.substring(0, serverUrl.length() - 1) : serverUrl) + "/agent/sync";
        this.app = app;
        this.key = key == null ? "" : key;
    }

    @Override
    public void run() {
        while (!Thread.currentThread().isInterrupted() && !dismissed) {
            try {
                sync();
                if (dismissed) {
                    // Someone disconnected this instance from the web screen: every watch is gone, and
                    // the agent stays in the program doing nothing until it is connected again.
                    reconcile(new ArrayList<>());
                    System.err.println("[lupa] disconnected by the server; no watches remain");
                    LupaAgent.unlinked();
                    return;
                }
                if (!outlines.isEmpty()) {
                    sync(); // someone is waiting for this answer: send it now, not in two seconds
                }
                if (!connected) {
                    connected = true;
                    System.err.println("[lupa] connected to server as application '" + app + "'");
                }
            } catch (Throwable failure) {
                if (connected || !complained) {
                    System.err.println("[lupa] " + trouble(failure, connected));
                }
                connected = false;
                complained = true;
            }
            try {
                Thread.sleep(INTERVAL_MILLIS);
            } catch (InterruptedException stop) {
                return;
            }
        }
    }

    /** The server is there and refuses the agent key. */
    private static final class WrongKey extends Exception {
        private static final long serialVersionUID = 1L;
    }

    /** One line for people about why the server cannot be used. The program itself goes on either way. */
    String trouble(Throwable failure, boolean wasConnected) {
        String server = syncUrl.substring(0, syncUrl.length() - "/agent/sync".length());
        if (failure instanceof WrongKey) {
            return "the server at " + server + " does not accept this agent key. The right one is in the server's output and in the file agent-key"
                    + " of its data folder. Trying again every two seconds";
        }
        if (failure instanceof java.net.MalformedURLException) {
            return "'" + server + "' is not a server address: it has to begin with http:// or https://, as in http://127.0.0.1:7400";
        }
        if (failure instanceof java.net.UnknownHostException) {
            return "there is no machine called " + failure.getMessage() + " (server address " + server + "). Trying again every two seconds";
        }
        return (wasConnected ? "lost the server at " + server + "." : failure instanceof java.net.ConnectException
                ? "nothing answers at " + server + ". Is the Lupa server running there?" : "cannot reach the server at " + server + ".")
                + " Trying again every two seconds (" + failure.getMessage() + ")";
    }

    private void sync() throws Exception {
        Map<String, String> serverByLocalId = new HashMap<>();
        List<Object> probes = new ArrayList<>();
        for (Map.Entry<String, String> entry : localByServerId.entrySet()) {
            serverByLocalId.put(entry.getValue(), entry.getKey());
            Probe probe = registry.get(entry.getValue());
            probes.add(probe == null
                    ? Json.object("id", entry.getKey(), "status", "EXPIRED", "hits", 0, "note", "removed on the agent")
                    : Json.object("id", entry.getKey(), "status", probe.status().name(), "hits", probe.hits(), "note", probe.note(), "code", probe.code));
        }
        for (Map.Entry<String, String> entry : refusedByServerId.entrySet()) {
            probes.add(Json.object("id", entry.getKey(), "status", "FAILED", "hits", 0, "note", entry.getValue()));
        }
        List<Object> events = new ArrayList<>();
        long lastSequence = sentSequence;
        int budget = 0;
        for (LupaRuntime.Event event : LupaRuntime.eventsAfter(sentSequence)) {
            // Full values can be large: keep one sync under the server's limit, the rest goes in the next.
            if (events.size() == MAX_EVENTS_PER_SYNC || (!events.isEmpty() && budget + event.text.length() > MAX_SYNC_TEXT)) {
                break;
            }
            budget += event.text.length();
            lastSequence = event.sequence;
            String serverId = serverByLocalId.get(event.probeId);
            if (serverId != null) { // events of probes set locally stay on this machine
                Map<String, Object> sent = Json.object("time", event.time, "probe", serverId, "location", event.location, "text", event.text);
                if (event.run > 0) {
                    sent.put("run", event.run);
                }
                events.add(sent);
            }
        }
        Map<String, Object> request = Json.object("agent", agentId, "app", app, "host", hostName(),
                "pid", ProcessHandle.current().pid(), "probes", probes, "events", events, "masking", Masking.rulesVersion());
        String commit = commit();
        if (!commit.isEmpty()) {
            request.put("commit", commit);
        }
        if (!outlines.isEmpty()) {
            request.put("described", new ArrayList<>(outlines));
            outlines.clear();
        }
        // If more classes have loaded, tell the server their names so that people can pick a class
        // instead of typing it: on each of the first calls, while the application is still starting,
        // then every half minute. Only names leave the process.
        List<String> classes = null;
        if (syncs++ < 10 || syncs % 15 == 0) {
            List<String> names = LupaRuntime.applicationClassNames();
            if (names.size() != classesSent) {
                classes = names;
                request.put("classes", names);
            }
        }
        List<Object> requests = RequestHook.collecting ? RequestHook.drain(200) : new ArrayList<>();
        if (!requests.isEmpty()) {
            request.put("requests", requests);
        }
        Map<String, Object> response;
        try {
            response = Json.parseObject(post(Json.write(request)));
        } catch (Exception failure) {
            RequestHook.restore(requests); // keep them for the next try
            throw failure;
        }
        if (response.get("slowMs") instanceof Number) {
            RequestHook.slowMs = Math.max(1, ((Number) response.get("slowMs")).intValue());
        }
        if (response.get("perMinute") instanceof Number) {
            RequestHook.perMinute = Math.max(1, ((Number) response.get("perMinute")).intValue());
        }
        if (response.get("masking") instanceof java.util.Map) {
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> rules = (java.util.Map<String, Object>) response.get("masking");
            Masking.apply(rules);
        }
        Trace.apply(response.get("trace"));
        if (response.get("capture") instanceof Boolean) {
            RequestHook.collecting = (Boolean) response.get("capture");
        }
        if (Boolean.TRUE.equals(response.get("disconnect"))) {
            dismissed = true;
            RequestHook.collecting = false;
            return;
        }
        sentSequence = lastSequence;
        if (classes != null) {
            classesSent = classes.size();
        }
        if (Boolean.TRUE.equals(response.get("sendClasses"))) {
            classesSent = -1; // the server has no names for this application, for example after its restart
            syncs = 0;
        }
        for (Object name : Json.list(response, "describe")) {
            if (outlines.size() < 5 && String.valueOf(name).matches("[\\w.$]{1,200}")) {
                outlines.add(LupaRuntime.outline(String.valueOf(name)));
            }
        }
        reconcile(Json.list(response, "probes"));
    }

    /** Creates the probes the server wants and this agent does not have yet; removes those it no longer wants. */
    @SuppressWarnings("unchecked")
    private void reconcile(List<Object> wanted) {
        Set<String> wantedIds = new HashSet<>();
        for (Object item : wanted) {
            if (!(item instanceof Map)) {
                continue;
            }
            Map<String, Object> spec = (Map<String, Object>) item;
            String serverId = Json.string(spec, "id", "");
            if (serverId.isEmpty()) {
                continue;
            }
            wantedIds.add(serverId);
            if (localByServerId.containsKey(serverId) || refusedByServerId.containsKey(serverId)) {
                continue;
            }
            List<String> expressions = new ArrayList<>();
            for (Object expression : Json.list(spec, "expr")) {
                expressions.add(String.valueOf(expression));
            }
            try {
                Probe probe = service.create(Json.string(spec, "kind", "line"), Json.string(spec, "class", null),
                        (int) Json.number(spec, "line", -1), (int) Json.number(spec, "endLine", 0), expressions,
                        (int) Json.number(spec, "maxHits", 50), (int) Json.number(spec, "ttl", 600),
                        Json.string(spec, "when", null), (int) Json.number(spec, "rate", 10));
                localByServerId.put(serverId, probe.id);
            } catch (ProbeService.Refused refused) {
                refusedByServerId.put(serverId, refused.getMessage());
            }
        }
        for (String serverId : new ArrayList<>(localByServerId.keySet())) {
            if (!wantedIds.contains(serverId)) {
                try {
                    service.remove(localByServerId.remove(serverId));
                } catch (Exception failure) {
                    System.err.println("[lupa] could not remove probe " + serverId + ": " + failure.getMessage());
                }
            }
        }
        refusedByServerId.keySet().retainAll(wantedIds);
    }

    private String post(String body) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(syncUrl).openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(10000);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        connection.setRequestProperty("X-Lupa-Agent-Key", key);
        try (OutputStream out = connection.getOutputStream()) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int status = connection.getResponseCode();
        if (status == 401) {
            throw new WrongKey();
        }
        if (status != 200) {
            throw new IllegalStateException("the server answered " + status);
        }
        try (InputStream in = connection.getInputStream()) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            in.transferTo(buffer);
            return buffer.toString(StandardCharsets.UTF_8);
        }
    }

    static String hostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception unresolved) {
            // A name that does not resolve is still the machine's name: containers often have one.
            try {
                String name = java.nio.file.Files.readString(java.nio.file.Path.of("/etc/hostname")).trim();
                if (!name.isEmpty()) {
                    return name;
                }
            } catch (Exception noFile) {
                // not Linux, or no such file
            }
            String named = System.getenv("HOSTNAME") != null ? System.getenv("HOSTNAME") : System.getenv("COMPUTERNAME");
            return named == null || named.isBlank() ? "unknown" : named;
        }
    }
}
