package dev.lupa.agent;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Small HTTP endpoint used to add, list and remove probes. It listens on the loopback
 * interface only, so it cannot be reached from another machine.
 *
 * <pre>
 * POST   /probes?class=com.acme.OrderService&amp;line=42&amp;expr=order.total,customerId
 * POST   /probes?class=com.acme.OrderService&amp;kind=exception
 * Optional on a line probe: when=discount%20%3E%2050 (a condition), rate=10 (hits per second at most)
 * GET    /probes
 * DELETE /probes/{id}
 * GET    /events
 * </pre>
 */
final class ControlServer {


    private final ProbeRegistry registry;
    private final ProbeService service;
    private final int port;
    private final String token;

    ControlServer(ProbeRegistry registry, int port, String token) {
        this.registry = registry;
        this.service = new ProbeService(registry);
        this.port = port;
        this.token = token == null || token.isBlank() ? null : token;
    }

    void start() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.createContext("/probes", this::probes);
        server.createContext("/events", this::events);
        server.setExecutor(Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "lupa-control");
            thread.setDaemon(true);
            return thread;
        }));
        // The server's own dispatcher thread takes after the thread that starts it. Started from a
        // daemon thread it is a daemon too, so the agent never keeps an application alive after its
        // main method has returned.
        Thread starter = new Thread(server::start, "lupa-control-start");
        starter.setDaemon(true);
        starter.start();
        try {
            starter.join();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** With a token configured, every request must carry it. Answers 401 and returns false otherwise. */
    private boolean allowed(HttpExchange exchange) throws IOException {
        if (token == null) {
            return true;
        }
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header != null && header.startsWith("Bearer ") && java.security.MessageDigest.isEqual(
                header.substring("Bearer ".length()).trim().getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
            return true;
        }
        respond(exchange, 401, error("this agent requires 'Authorization: Bearer <token>'"));
        return false;
    }

    private void probes(HttpExchange exchange) throws IOException {
        if (!allowed(exchange)) {
            return;
        }
        try {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            if ("GET".equals(method) && "/probes".equals(path)) {
                respond(exchange, 200, listProbes());
            } else if ("POST".equals(method) && "/probes".equals(path)) {
                addProbe(exchange);
            } else if ("DELETE".equals(method) && path.startsWith("/probes/")) {
                removeProbe(exchange, path.substring("/probes/".length()));
            } else {
                respond(exchange, 405, error("unsupported request"));
            }
        } catch (RuntimeException failure) {
            respond(exchange, 500, error(String.valueOf(failure)));
        }
    }

    private void addProbe(HttpExchange exchange) throws IOException {
        Map<String, String> query = query(exchange);
        List<String> expressions = new ArrayList<>();
        for (String expression : query.getOrDefault("expr", "").split(",")) {
            expressions.add(expression);
        }
        try {
            Probe probe = service.create(query.get("kind"), query.get("class"), parseInt(query.get("line"), -1),
                    parseInt(query.get("endLine"), 0), expressions, parseInteger(query.get("maxHits")), parseInteger(query.get("ttl")),
                    query.get("when"), parseInteger(query.get("rate")));
            respond(exchange, probe.status() == Probe.Status.FAILED ? 500 : 201, json(probe));
        } catch (ProbeService.Refused refused) {
            respond(exchange, refused.status, error(refused.getMessage()));
        }
    }

    private void removeProbe(HttpExchange exchange, String id) throws IOException {
        try {
            if (service.remove(id)) {
                respond(exchange, 200, "{\"removed\":\"" + escape(id) + "\"}");
            } else {
                respond(exchange, 404, error("no probe with id " + id));
            }
        } catch (Exception failure) {
            respond(exchange, 500, error(failure.getMessage()));
        }
    }

    private void events(HttpExchange exchange) throws IOException {
        if (!allowed(exchange)) {
            return;
        }
        StringBuilder body = new StringBuilder("[");
        for (LupaRuntime.Event event : LupaRuntime.events()) {
            if (body.length() > 1) {
                body.append(',');
            }
            body.append("\n  {\"time\":\"").append(escape(event.time))
                    .append("\",\"probe\":\"").append(escape(event.probeId))
                    .append("\",\"location\":\"").append(escape(event.location))
                    .append("\",\"text\":\"").append(escape(event.text)).append('"');
            if (event.run > 0) {
                body.append(",\"run\":").append(event.run);
            }
            body.append('}');
        }
        respond(exchange, 200, body.append("\n]").toString());
    }

    private String listProbes() {
        StringBuilder body = new StringBuilder("[");
        for (Probe probe : registry.all()) {
            if (body.length() > 1) {
                body.append(',');
            }
            body.append("\n  ").append(json(probe));
        }
        return body.append("\n]").toString();
    }

    private static String json(Probe probe) {
        return "{\"id\":\"" + escape(probe.id)
                + "\",\"kind\":\"" + probe.kind.name().toLowerCase(java.util.Locale.ROOT)
                + "\",\"class\":\"" + escape(probe.className)
                + "\",\"line\":" + probe.line
                + ",\"expr\":\"" + escape(String.join(",", probe.expressions))
                + "\",\"status\":\"" + probe.status()
                + "\",\"hits\":" + probe.hits()
                + ",\"maxHits\":" + probe.maxHits
                + ",\"when\":\"" + escape(probe.condition == null ? "" : probe.condition.text)
                + "\",\"rate\":" + probe.maxPerSecond
                + ",\"skipped\":" + probe.skipped()
                + ",\"note\":\"" + escape(probe.note()) + "\"}";
    }

    private static String error(String message) {
        return "{\"error\":\"" + escape(message) + "\"}";
    }

    static String escape(String text) {
        StringBuilder out = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        return out.toString();
    }

    private static Map<String, String> query(HttpExchange exchange) {
        Map<String, String> values = new HashMap<>();
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw == null) {
            return values;
        }
        for (String pair : raw.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0) {
                values.put(URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
            }
        }
        return values;
    }

    private static int parseInt(String text, int fallback) {
        try {
            return text == null ? fallback : Integer.parseInt(text.trim());
        } catch (NumberFormatException invalid) {
            return fallback;
        }
    }

    private static Integer parseInteger(String text) {
        try {
            return text == null ? null : Integer.valueOf(text.trim());
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = (body + "\n").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
