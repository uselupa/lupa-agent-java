package dev.lupa.agent;

import java.io.File;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.sun.tools.attach.VirtualMachine;

import dev.lupa.protocol.Json;

/**
 * Command line front end:
 *
 * <pre>
 * lupa attach &lt;pid&gt;                       load the agent into a running JVM
 * lupa add &lt;Class:line&gt; [expr,expr...]    add a log point
 * lupa watch &lt;Class&gt;                      capture variables when an exception leaves the class
 * lupa list                               show log points
 * lupa rm &lt;id&gt;                            remove a log point
 * lupa events                             show captured values
 * </pre>
 *
 * Options: --port N, --max-hits N, --ttl SECONDS; for attach also --mask name,name and --quiet
 */
public final class LupaCli {

    private static String localToken;

    private LupaCli() {
    }

    public static void main(String[] rawArgs) throws Exception {
        List<String> args = new ArrayList<>();
        int port = LupaAgent.DEFAULT_PORT;
        String maxHits = null;
        String ttl = null;
        String mask = null;
        String show = null;
        String when = null;
        String rate = null;
        boolean quiet = false;
        String server = System.getenv("LUPA_SERVER");
        String token = System.getenv("LUPA_TOKEN") != null ? System.getenv("LUPA_TOKEN") : System.getenv("LUPA_LOCAL_TOKEN");
        String app = null;
        String instance = null;
        if (rawArgs.length > 0 && "host".equals(rawArgs[0])) {
            // the agent for a whole machine: finds the programs here and connects the ones picked in the web screen
            String key = System.getenv("LUPA_AGENT_KEY");
            for (int i = 1; i < rawArgs.length; i++) {
                switch (rawArgs[i]) {
                    case "--server": server = value(rawArgs, ++i); break;
                    case "--key": key = value(rawArgs, ++i); break;
                    default: System.err.println("lupa: unknown option " + rawArgs[i]); System.exit(2);
                }
            }
            HostAgent.run(server, key);
            return;
        }
        for (int i = 0; i < rawArgs.length; i++) {
            switch (rawArgs[i]) {
                case "--port": port = Integer.parseInt(value(rawArgs, ++i)); break;
                case "--max-hits": maxHits = value(rawArgs, ++i); break;
                case "--ttl": ttl = value(rawArgs, ++i); break;
                case "--mask": mask = value(rawArgs, ++i); break;
                case "--show": show = value(rawArgs, ++i); break;
                case "--when": when = value(rawArgs, ++i); break;
                case "--rate": rate = value(rawArgs, ++i); break;
                case "--quiet": quiet = true; break;
                case "--server": server = value(rawArgs, ++i); break;
                case "--token": token = value(rawArgs, ++i); break;
                case "--app": app = value(rawArgs, ++i); break;
                case "--instance": instance = value(rawArgs, ++i); break;
                default: args.add(rawArgs[i]);
            }
        }
        if (args.isEmpty()) {
            usage();
            return;
        }
        if (server != null && !"attach".equals(args.get(0))) {
            viaServer(server, token, app, args, maxHits, ttl, when, rate, instance);
            return;
        }
        localToken = token;
        String base = "http://127.0.0.1:" + port;
        switch (args.get(0)) {
            case "attach":
                require(args, 2);
                attach(args.get(1), port, mask, show, quiet, token);
                break;
            case "add":
                require(args, 2);
                add(base, args.get(1), args.size() > 2 ? args.get(2) : "", maxHits, ttl, when, rate);
                break;
            case "watch":
                require(args, 2);
                if (when != null) {
                    System.err.println("--when applies to add, not to watch");
                    System.exit(2);
                }
                send("POST", base + "/probes?kind=exception&class=" + encode(args.get(1))
                        + (maxHits != null ? "&maxHits=" + encode(maxHits) : "")
                        + (ttl != null ? "&ttl=" + encode(ttl) : ""));
                break;
            case "list":
                send("GET", base + "/probes");
                break;
            case "rm":
                require(args, 2);
                send("DELETE", base + "/probes/" + encode(args.get(1)));
                break;
            case "events":
                send("GET", base + "/events");
                break;
            default:
                usage();
        }
    }

    /** The same commands, sent to a Lupa server so that they reach every instance of an application. */
    private static void viaServer(String server, String token, String app, List<String> args, String maxHits, String ttl,
                                  String when, String rate, String instance)
            throws Exception {
        String base = server.endsWith("/") ? server.substring(0, server.length() - 1) : server;
        String command = args.get(0);
        switch (command) {
            case "apps":
                send("GET", base + "/apps", token, null);
                break;
            case "add":
            case "watch": {
                require(args, 2);
                if (app == null) {
                    System.err.println("with a server, say which application: --app <name> (see: lupa apps)");
                    System.exit(2);
                }
                String target = args.get(1);
                Map<String, Object> body = Json.object("app", app, "kind", "add".equals(command) ? "line" : "exception");
                if ("add".equals(command)) {
                    int colon = target.lastIndexOf(':');
                    if (colon < 1 || !target.substring(colon + 1).matches("\\d+")) {
                        System.err.println("expected <fully.qualified.Class:line>, for example com.acme.OrderService:42");
                        System.exit(2);
                    }
                    body.put("class", target.substring(0, colon));
                    body.put("line", Long.parseLong(target.substring(colon + 1)));
                    body.put("expr", args.size() > 2 ? List.of(args.get(2).split(",")) : List.of());
                } else {
                    body.put("class", target);
                }
                if (maxHits != null) {
                    body.put("maxHits", Long.parseLong(maxHits));
                }
                if (ttl != null) {
                    body.put("ttl", Long.parseLong(ttl));
                }
                if (when != null) {
                    body.put("when", when);
                }
                if (rate != null) {
                    body.put("rate", Long.parseLong(rate));
                }
                if (instance != null) {
                    body.put("instances", List.of(instance.split(",")));
                }
                send("POST", base + "/probes", token, Json.write(body));
                break;
            }
            case "list":
                send("GET", base + "/probes", token, null);
                break;
            case "rm":
                require(args, 2);
                send("DELETE", base + "/probes/" + encode(args.get(1)), token, null);
                break;
            case "events":
                send("GET", base + "/events" + (app != null ? "?app=" + encode(app) : ""), token, null);
                break;
            case "audit":
                send("GET", base + "/audit", token, null);
                break;
            default:
                usage();
        }
    }

    private static void attach(String pid, int port, String mask, String show, boolean quiet, String token) throws Exception {
        String options = "port=" + port;
        if (mask != null) {
            if (!mask.matches("[A-Za-z0-9_]+(,[A-Za-z0-9_]+)*")) {
                System.err.println("--mask takes names separated by commas, for example --mask iban,salary");
                System.exit(2);
            }
            options += ",mask=" + mask.replace(',', ':');
        }
        if (show != null) {
            if (!show.matches("[A-Za-z0-9_]+(,[A-Za-z0-9_]+)*")) {
                System.err.println("--show takes names separated by commas, for example --show id,status,total");
                System.exit(2);
            }
            options += ",show=" + show.replace(',', ':');
        }
        if (quiet) {
            options += ",stderr=off";
        }
        if (token != null) {
            if (!token.matches("[A-Za-z0-9._~-]{8,}")) {
                System.err.println("--token for attach must be at least 8 letters, digits or . _ ~ -");
                System.exit(2);
            }
            options += ",token=" + token;
        }
        String jar = new File(LupaCli.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getAbsolutePath();
        VirtualMachine vm = VirtualMachine.attach(pid);
        try {
            vm.loadAgent(jar, options);
        } finally {
            vm.detach();
        }
        System.out.println("agent loaded into JVM " + pid + ", control endpoint http://127.0.0.1:" + port);
    }

    private static void add(String base, String target, String expressions, String maxHits, String ttl,
                            String when, String rate) throws Exception {
        int colon = target.lastIndexOf(':');
        if (colon < 1) {
            System.err.println("expected <fully.qualified.Class:line>, for example com.acme.OrderService:42");
            System.exit(2);
        }
        StringBuilder url = new StringBuilder(base).append("/probes?class=").append(encode(target.substring(0, colon)))
                .append("&line=").append(encode(target.substring(colon + 1)));
        if (!expressions.isEmpty()) {
            url.append("&expr=").append(encode(expressions));
        }
        if (maxHits != null) {
            url.append("&maxHits=").append(encode(maxHits));
        }
        if (ttl != null) {
            url.append("&ttl=").append(encode(ttl));
        }
        if (when != null) {
            url.append("&when=").append(encode(when));
        }
        if (rate != null) {
            url.append("&rate=").append(encode(rate));
        }
        send("POST", url.toString());
    }

    private static void send(String method, String url) throws Exception {
        send(method, url, localToken, null);
    }

    private static void send(String method, String url, String token, String body) throws Exception {
        boolean local = "127.0.0.1".equals(URI.create(url).getHost()) || "localhost".equals(URI.create(url).getHost());
        HttpClient.Builder builder = HttpClient.newBuilder();
        if (local) {
            builder.proxy(ProxySelector.of(null)); // never send a loopback request through a proxy
        }
        HttpClient client = builder.build();
        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(URI.create(url))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            requestBuilder.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            requestBuilder.header("Content-Type", "application/json; charset=utf-8");
        }
        HttpRequest request = requestBuilder.build();
        try {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            System.out.print(response.body());
            if (response.statusCode() >= 400) {
                System.exit(1);
            }
        } catch (java.net.ConnectException notRunning) {
            System.err.println(url.contains("/apps") || url.contains("/audit") || body != null
                    ? "no Lupa server is listening at " + URI.create(url).getAuthority()
                    : "no Lupa agent is listening at " + URI.create(url).getAuthority()
                            + ". Start the application with -javaagent or run: lupa attach <pid>");
            System.exit(1);
        }
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    private static String value(String[] args, int index) {
        if (index >= args.length) {
            usage();
            System.exit(2);
        }
        return args[index];
    }

    private static void require(List<String> args, int count) {
        if (args.size() < count) {
            usage();
            System.exit(2);
        }
    }

    private static void usage() {
        System.out.println(String.join(System.lineSeparator(),
                "Lupa - see inside running Java, no redeploy",
                "",
                "  lupa attach <pid>                      load the agent into a running JVM",
                "  lupa add <Class:line> [expr,expr...]   add a log point (no expr = all local variables)",
                "  lupa watch <Class>                     capture variables when an exception leaves the class",
                "  lupa list                              show log points and watches",
                "  lupa rm <id>                           remove a log point or watch",
                "  lupa events                            show captured values",
                "",
                "Options: --port N (default 7070), --max-hits N (default 50, watch 20), --ttl SECONDS (default 600)",
                "With a server (--server URL --token T, or LUPA_SERVER and LUPA_TOKEN): the same commands reach",
                "  every instance of an application. Add --app NAME to add and watch. Also: lupa apps, lupa audit.",
                "  --instance ID,ID sends it only to those instances (ids are shown by lupa apps).",
                "Local use with a token: lupa attach <pid> --token T, then pass --token T to the other commands.",
                "  The token is also read from LUPA_TOKEN, or from LUPA_LOCAL_TOKEN, which the agent itself uses.",
                "With add: --when 'discount > 50 && status == \"PAID\"' (report only then), --rate N (hits per second, default 10)",
                "Values can be paths: order.total, items[0].price, items.size(), status.name()",
                "With attach: --show name,name (show only values with these names, mask everything else),",
                "With attach: --mask name,name (extra names whose values are never shown),",
                "             --quiet (do not print captured values to the application's standard error)"));
    }
}
