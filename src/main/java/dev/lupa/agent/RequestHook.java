package dev.lupa.agent;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Remembers the web requests an application serves, for the Lupa server to keep for a few days.
 *
 * <p>{@link RequestTransformer} makes the servlet entry point call {@link #enter} and {@link #exit}
 * around every request. What is kept: method, path, query, status, duration, a few headers, and
 * for a request that ended in an exception its type, message and stack. Authorization, cookies and
 * anything named like a secret are never kept, and what remains goes through the same masking as
 * captured values. Request and response bodies are not kept yet.
 *
 * <p>Everything here must stay out of the application's way: no call may throw, and the queue of
 * requests waiting to be sent is bounded.
 */
public final class RequestHook {

    private static final int MAX_STACK = 6000;
    private static final int MAX_WAITING = 5000;
    private static final int MAX_HEADERS = 30;
    static volatile int slowMs = 800;
    static volatile int perMinute = Integer.getInteger("lupa.requests.max-per-minute", 1200);
    private static final String[] NEVER_KEPT = {"auth", "cookie", "token", "key", "secret", "session", "csrf", "xsrf", "password", "credential"};

    /** Set from the server's answer: whether this application's requests are being kept. */
    static volatile boolean collecting;

    private static final ConcurrentLinkedQueue<Map<String, Object>> WAITING = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger WAITING_COUNT = new AtomicInteger();
    private static final AtomicLong DROPPED = new AtomicLong();
    private static final AtomicLong COUNTER = new AtomicLong();
    private static final ThreadLocal<Active> ACTIVE = new ThreadLocal<>();
    private static final Map<Class<?>, Access> ACCESS = new ConcurrentHashMap<>();
    private static final String RUN = Long.toString(System.currentTimeMillis() % 1_000_000_000L, 36);
    private static volatile long windowStart;
    private static final AtomicInteger WINDOW_COUNT = new AtomicInteger();

    private RequestHook() {
    }

    /** The request on this thread so far. Nested calls (forwards, error pages) belong to the outer request. */
    private static final class Active {
        int depth = 1;
        boolean recording;
        long startNanos;
        long startMillis;
        String method = "";
        String path = "";
        String query = "";
        Map<String, Object> headers;
        List<Object> frames;
        List<Object> logs;
        List<Object> calls;
        Trace.Run trace;
    }

    private static final int MAX_CALLS = 100;

    /** The first frame of the application's own code on this thread's stack: where the call was made from. */
    private static String site() {
        for (StackTraceElement frame : new Throwable().getStackTrace()) {
            String name = frame.getClassName();
            if (AutoErrors.application(name) && frame.getLineNumber() > 0) {
                return name.substring(name.lastIndexOf('.') + 1) + "." + frame.getMethodName() + ":" + frame.getLineNumber();
            }
        }
        return null;
    }

    /** A call the application made to its database while serving the request on this thread. */
    static void call(String kind, String sql, long millis, long rows, String error) {
        try {
            Active active = ACTIVE.get();
            if (active == null || !active.recording) {
                return;
            }
            if (active.calls == null) {
                active.calls = new ArrayList<>();
            }
            if (active.calls.size() >= MAX_CALLS) {
                return;
            }
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("kind", kind);
            line.put("sql", sql == null ? "" : Masking.scrub(clip(sql, 500)));
            line.put("ms", millis);
            line.put("at", Math.max(0, (System.nanoTime() - active.startNanos) / 1_000_000 - millis));
            if (rows >= 0) {
                line.put("rows", rows);
            }
            if (error != null) {
                line.put("error", Masking.scrub(clip(error, 200)));
            }
            String site = site();
            if (site != null) {
                line.put("site", site);
            }
            active.calls.add(line);
        } catch (Throwable ignored) {
            // the application's call must go on
        }
    }

    /** The public methods of the servlet interfaces, found once per request class. */
    private static final class Access {
        Method method, uri, query, headerNames, header;
        Method status; // on the response; filled when the response class is first seen
    }

    /** Called when a servlet starts serving a request. Never throws. */
    public static void enter(Object request) {
        try {
            Active active = ACTIVE.get();
            if (active != null) {
                active.depth++;
                return;
            }
            active = new Active();
            active.startNanos = System.nanoTime();
            active.recording = collecting && allowed() && !errorPage(request);
            if (active.recording) {
                active.startMillis = System.currentTimeMillis();
                Access access = access(request);
                if (request != null) {
                    LogCapture.installOnce(request.getClass().getClassLoader());
                }
                if (access == null) {
                    active.recording = false;
                } else {
                    active.method = text(access.method, request);
                    active.path = Masking.scrub(clip(text(access.uri, request), 500));
                    active.query = maskQuery(text(access.query, request));
                    active.headers = headers(access, request);
                    active.trace = Trace.claim(active.method, active.path);
                }
            }
            ACTIVE.set(active);
        } catch (Throwable ignored) {
            // the application's request must go on
        }
    }

    private static final ThreadLocal<Boolean> DEFERRED = new ThreadLocal<>();
    private static final ThreadLocal<Map<String, Object>> PENDING = new ThreadLocal<>();

    /**
     * Called by the Spring Boot starter's filter before the request is passed on: the record of this request
     * is held back until {@link #finish} adds the bodies, which are only known once the filter chain has returned.
     */
    public static void defer() {
        DEFERRED.set(Boolean.TRUE);
        PENDING.remove();
    }

    /** Called by the starter's filter when the request is done. Bodies are masked here; null means there is none to keep. */
    public static void finish(String requestBody, String requestType, String responseBody, String responseType) {
        try {
            DEFERRED.remove();
            Map<String, Object> record = PENDING.get();
            PENDING.remove();
            if (record == null) {
                return;
            }
            if (requestBody != null) {
                record.put("requestBody", Masking.scrubBody(clip(requestBody, 16000), requestType));
                record.put("requestType", clip(requestType == null ? "" : requestType, 100));
            }
            if (responseBody != null) {
                record.put("responseBody", Masking.scrubBody(clip(responseBody, 16000), responseType));
                record.put("responseType", clip(responseType == null ? "" : responseType, 100));
            }
            offer(record);
        } catch (Throwable ignored) {
            // the application's request must go on
        }
    }

    private static final int MAX_LOG_LINES = 100;

    /** A line the application logged, taken by {@link LogCapture} on the thread that serves a request. */
    static void logLine(String level, String logger, String text) {
        try {
            Active active = ACTIVE.get();
            if (active == null || !active.recording) {
                return;
            }
            if (active.logs == null) {
                active.logs = new ArrayList<>();
            }
            if (active.logs.size() >= MAX_LOG_LINES) {
                return;
            }
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("ms", Math.max(0, (System.nanoTime() - active.startNanos) / 1_000_000));
            line.put("level", clip(level, 10));
            line.put("logger", clip(logger == null ? "" : logger, 200));
            line.put("text", Masking.scrub(clip(text == null ? "" : text, 500)));
            String site = site();
            if (site != null) {
                line.put("site", site);
            }
            active.logs.add(line);
        } catch (Throwable ignored) {
            // logging must go on
        }
    }

    private static final int MAX_FRAMES = 12;
    private static final int MAX_VARIABLES = 30;

    /**
     * Called by the exception watch of an application class, while an exception leaves one of its methods:
     * the variables of that method at that moment. They belong to the request being served on this thread.
     */
    static void frame(String where, int line, List<String[]> variables) {
        try {
            Active active = ACTIVE.get();
            if (active == null || !active.recording) {
                return;
            }
            if (active.frames == null) {
                active.frames = new ArrayList<>();
            }
            if (active.frames.size() >= MAX_FRAMES) {
                return;
            }
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("where", where);
            frame.put("line", line);
            List<Object> vars = new ArrayList<>();
            for (String[] variable : variables) {
                if (vars.size() >= MAX_VARIABLES) {
                    break;
                }
                vars.add(List.of(variable[0], Masking.scrub(clip(variable[1], 300))));
            }
            frame.put("vars", vars);
            active.frames.add(frame);
        } catch (Throwable ignored) {
            // the application's request must go on
        }
    }

    /** Called when the servlet returns or throws. {@code failure} is null on a normal return. Never throws. */
    public static void exit(Throwable failure, Object request, Object response) {
        try {
            Active active = ACTIVE.get();
            if (active == null || --active.depth > 0) {
                return;
            }
            ACTIVE.remove();
            if (!active.recording) {
                return;
            }
            Map<String, Object> record = new LinkedHashMap<>();
            record.put("id", RUN + "-" + Long.toString(COUNTER.incrementAndGet(), 36));
            record.put("time", Instant.ofEpochMilli(active.startMillis).toString());
            record.put("method", active.method);
            record.put("path", active.path);
            record.put("query", active.query);
            long millis = Math.max(0, (System.nanoTime() - active.startNanos) / 1_000_000);
            record.put("ms", millis);
            int status = status(request, response);
            if (failure != null && status < 400) {
                status = 500; // the container sets the error status after the servlet has thrown
            }
            record.put("status", status);
            record.put("headers", active.headers);
            if (active.logs != null && !active.logs.isEmpty()) {
                record.put("logs", active.logs);
            }
            if (active.calls != null && !active.calls.isEmpty()) {
                record.put("calls", active.calls);
            }
            Map<String, Object> traced = Trace.finish(active.trace);
            if (traced != null) {
                record.put("trace", traced);
            }
            if (failure != null) {
                AutoErrors.watch(failure);
                if (active.frames != null && !active.frames.isEmpty()) {
                    record.put("values", active.frames);
                }
                record.put("error", failure.getClass().getName());
                record.put("errorMessage", Masking.scrub(clip(String.valueOf(failure.getMessage()), 500)));
                record.put("stack", Masking.scrub(clip(stack(failure, MAX_STACK), MAX_STACK)));
            }
            if (Boolean.TRUE.equals(DEFERRED.get())) {
                PENDING.set(record); // the starter's filter adds the bodies and offers it
            } else {
                offer(record);
            }
        } catch (Throwable ignored) {
            // the application's request must go on
        }
    }

    // ---- what goes to the server

    /** Takes up to {@code max} requests waiting to be sent. */
    static List<Object> drain(int max) {
        List<Object> taken = new ArrayList<>();
        Map<String, Object> next;
        while (taken.size() < max && (next = WAITING.poll()) != null) {
            WAITING_COUNT.decrementAndGet();
            taken.add(next);
        }
        return taken;
    }

    /** Puts requests back after a failed send, oldest first, as far as there is room. */
    @SuppressWarnings("unchecked")
    static void restore(List<Object> failed) {
        for (Object item : failed) {
            if (WAITING_COUNT.get() >= MAX_WAITING) {
                DROPPED.incrementAndGet();
                continue;
            }
            WAITING.add((Map<String, Object>) item);
            WAITING_COUNT.incrementAndGet();
        }
    }

    static long dropped() {
        return DROPPED.get();
    }

    private static void offer(Map<String, Object> record) {
        if (WAITING_COUNT.get() >= MAX_WAITING) {
            DROPPED.incrementAndGet();
            return;
        }
        WAITING.add(record);
        WAITING_COUNT.incrementAndGet();
    }

    /** At most a fixed number of requests a minute are kept, so a busy application cannot flood the server. */
    private static boolean allowed() {
        long now = System.currentTimeMillis();
        if (now - windowStart > 60_000) {
            windowStart = now;
            WINDOW_COUNT.set(0);
        }
        if (WINDOW_COUNT.incrementAndGet() > perMinute) {
            DROPPED.incrementAndGet();
            return false;
        }
        return true;
    }

    // ---- reading the request

    private static Access access(Object request) {
        if (request == null) {
            return null;
        }
        Access known = ACCESS.get(request.getClass());
        if (known != null) {
            return known.method == null ? null : known;
        }
        Access found = new Access();
        Class<?> iface = httpInterface(request.getClass(), "HttpServletRequest");
        if (iface != null) {
            try {
                found.method = iface.getMethod("getMethod");
                found.uri = iface.getMethod("getRequestURI");
                found.query = iface.getMethod("getQueryString");
                found.headerNames = iface.getMethod("getHeaderNames");
                found.header = iface.getMethod("getHeader", String.class);
            } catch (ReflectiveOperationException unavailable) {
                found.method = null;
            }
        }
        ACCESS.put(request.getClass(), found);
        return found.method == null ? null : found;
    }

    /** True for the container's own forward to an error page: that is part of the request that failed, not a new one. */
    private static boolean errorPage(Object request) {
        try {
            Class<?> iface = httpInterface(request.getClass(), "HttpServletRequest");
            if (iface == null) {
                return false;
            }
            Object type = iface.getMethod("getDispatcherType").invoke(request);
            return type != null && "ERROR".equals(String.valueOf(type));
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /** The servlet interface with this simple name, javax or jakarta, among the interfaces of a class. */
    private static Class<?> httpInterface(Class<?> type, String simpleName) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            for (Class<?> iface : allInterfaces(current)) {
                String name = iface.getName();
                if (name.equals("javax.servlet.http." + simpleName) || name.equals("jakarta.servlet.http." + simpleName)) {
                    return iface;
                }
            }
        }
        return null;
    }

    private static List<Class<?>> allInterfaces(Class<?> type) {
        List<Class<?>> found = new ArrayList<>();
        for (Class<?> iface : type.getInterfaces()) {
            found.add(iface);
            found.addAll(allInterfaces(iface));
        }
        return found;
    }

    private static int status(Object request, Object response) {
        try {
            if (response == null) {
                return 0;
            }
            Class<?> iface = httpInterface(response.getClass(), "HttpServletResponse");
            if (iface == null) {
                return 0;
            }
            Object value = iface.getMethod("getStatus").invoke(response);
            return value instanceof Integer ? (Integer) value : 0;
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return 0;
        }
    }

    private static String text(Method method, Object target) {
        try {
            Object value = method.invoke(target);
            return value == null ? "" : value.toString();
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return "";
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> headers(Access access, Object request) {
        Map<String, Object> kept = new LinkedHashMap<>();
        try {
            Object names = access.headerNames.invoke(request);
            if (!(names instanceof Enumeration)) {
                return kept;
            }
            Enumeration<String> list = (Enumeration<String>) names;
            while (list.hasMoreElements() && kept.size() < MAX_HEADERS) {
                String name = list.nextElement();
                if (name == null || neverKept(name)) {
                    continue;
                }
                Object value = access.header.invoke(request, name);
                kept.put(name.toLowerCase(Locale.ROOT), Masking.scrub(clip(String.valueOf(value), 300)));
            }
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            // keep what was read
        }
        return kept;
    }

    private static boolean neverKept(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        for (String fragment : NEVER_KEPT) {
            if (lower.contains(fragment)) {
                return true;
            }
        }
        return Masking.sensitive(name);
    }

    /** Keeps the names of the query parameters and hides the values of those named like secrets. */
    static String maskQuery(String query) {
        if (query == null || query.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (String part : clip(query, 1000).split("&")) {
            int cut = part.indexOf('=');
            String name = cut < 0 ? part : part.substring(0, cut);
            String decoded;
            try {
                decoded = URLDecoder.decode(name, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException malformed) {
                decoded = name;
            }
            String value = cut < 0 ? null : part.substring(cut + 1);
            if (out.length() > 0) {
                out.append('&');
            }
            if (value == null) {
                out.append(name);
            } else if (neverKept(decoded)) {
                out.append(name).append('=').append(Masking.MASK);
            } else {
                String shown;
                try {
                    shown = URLDecoder.decode(value, StandardCharsets.UTF_8);
                } catch (IllegalArgumentException malformed) {
                    shown = value;
                }
                out.append(name).append('=').append(Masking.scrub(shown));
            }
        }
        return out.toString();
    }

    /**
     * The stack trace as Java prints it. The real cause comes last there, below the long stack of the web container: when the
     * whole text is over the limit, the frames of every part are cut evenly, so that no cause is lost.
     */
    static String stack(Throwable failure, int max) {
        StringWriter whole = new StringWriter();
        failure.printStackTrace(new PrintWriter(whole));
        if (whole.getBuffer().length() <= max) {
            return whole.toString();
        }
        String[] lines = whole.toString().split("\\R");
        for (int keep = 40; keep > 2; keep--) {
            StringBuilder text = new StringBuilder();
            int inPart = 0;
            int left = 0;
            for (String line : lines) {
                boolean frame = line.stripLeading().startsWith("at ");
                if (frame && ++inPart > keep) {
                    left++;
                    continue;
                }
                if (!frame) {
                    if (left > 0) {
                        text.append("\t... ").append(left).append(" frames left out\n");
                    }
                    inPart = 0;
                    left = 0;
                }
                text.append(line).append('\n');
            }
            if (left > 0) {
                text.append("\t... ").append(left).append(" frames left out\n");
            }
            if (text.length() <= max) {
                return text.toString();
            }
        }
        return whole.toString();
    }

    static String clip(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }
}
