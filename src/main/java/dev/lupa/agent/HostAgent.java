package dev.lupa.agent;

import dev.lupa.protocol.Json;
import dev.lupa.protocol.Processes;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The agent for a whole machine. It is started once, finds the programs running there and tells
 * the Lupa server about them, so they show up in the web screen. When someone picks one, the
 * server says so in its next answer and this loads the agent into that program: no restart, no
 * change to how the program is started. It only ever calls out to the server.
 */
public final class HostAgent {
    private final String server;
    private final String key;
    private final String jar;
    private final String host;
    private final String user = System.getProperty("user.name", "");
    private final List<Object> results = new ArrayList<>();

    private HostAgent(String server, String key) throws Exception {
        this.server = server.endsWith("/") ? server.substring(0, server.length() - 1) : server;
        this.key = key;
        this.jar = Paths.get(HostAgent.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toAbsolutePath().toString();
        this.host = ServerLink.hostName();
    }

    /** Runs until stopped. */
    public static void run(String server, String key) throws Exception {
        if (server == null || server.isEmpty() || key == null || key.isEmpty()) {
            System.err.println("lupa: the agent needs the server's address and the agent key: --server URL --key KEY (or LUPA_SERVER and LUPA_AGENT_KEY)");
            System.exit(2);
        }
        HostAgent agent = new HostAgent(server, key);
        System.out.println("[lupa] agent for " + agent.host + ": telling " + agent.server + " which programs run here, as user " + agent.user);
        boolean reached = false;
        String lastProblem = "";
        while (true) {
            try {
                agent.round();
                if (!reached) {
                    System.out.println("[lupa] connected. Open the web screen, press + Connect and pick a program.");
                }
                reached = true;
                lastProblem = "";
            } catch (Exception failure) {
                String problem = String.valueOf(failure.getMessage() == null ? failure : failure.getMessage());
                if (!problem.equals(lastProblem)) {
                    System.err.println("[lupa] the server could not be reached (" + problem + "); trying again every few seconds");
                }
                lastProblem = problem;
                reached = false;
            }
            Thread.sleep(3000);
        }
    }

    @SuppressWarnings("unchecked")
    private void round() throws Exception {
        Map<String, Object> report = Processes.list(Set.of());
        report.put("id", host + "/" + user);
        report.put("host", host);
        report.put("user", user);
        report.put("results", new ArrayList<>(results));
        String answer = post(Json.write(report));
        results.clear();
        for (Object wanted : Json.list(Json.parseObject(answer), "connect")) {
            Map<String, Object> one = (Map<String, Object>) wanted;
            long pid = Json.number(one, "pid", 0);
            String app = Json.string(one, "app", "");
            if (!app.matches("[A-Za-z0-9._-]{1,64}")) {
                continue;
            }
            String problem = Processes.unreachable(pid, server);
            if (problem == null && "python".equals(Json.string(one, "language", "java"))) {
                problem = Processes.joinPython(pid, Paths.get(jar).resolveSibling("python").resolve("lupa-agent-python.zip"), server, app, key);
                System.out.println("[lupa] " + (problem == null ? "connected Python process " + pid + " as " + app : problem));
                results.add(Json.object("pid", pid, "problem", problem == null ? "" : problem));
                continue;
            }
            problem = problem != null ? problem + " as --server when starting the agent" : Processes.attach(pid, jar, "server=" + server + ",app=" + app + ",key=" + key + ",stderr=off");
            System.out.println("[lupa] " + (problem == null ? "connected process " + pid + " as " + app : problem));
            results.add(Json.object("pid", pid, "problem", problem == null ? "" : problem));
        }
    }

    private String post(String body) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(server + "/agent/host").openConnection();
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
        if (status != 200) {
            throw new IllegalStateException(status == 401 ? "the server refused the agent key" : "the server answered " + status);
        }
        try (InputStream in = connection.getInputStream()) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            in.transferTo(buffer);
            return buffer.toString(StandardCharsets.UTF_8);
        }
    }
}
