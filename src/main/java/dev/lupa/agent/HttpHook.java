package dev.lupa.agent;

import java.lang.reflect.Method;
import java.net.URI;

/**
 * Receives the calls the application makes to other services over HTTP (Spring's RestTemplate, Apache HttpClient 4 and 5,
 * OkHttp). The outermost call on a thread is recorded once, as "METHOD https://host/path": the query, user name and
 * fragment are dropped, and neither headers nor bodies are read.
 */
public final class HttpHook {

    private static final class Call {
        int depth;
        long started;
        Object self;
        Object first;
        Object second;
        Object third;
    }

    private static final ThreadLocal<Call> CURRENT = new ThreadLocal<>();

    private HttpHook() {
    }

    public static void enter(Object self, Object first, Object second, Object third) {
        try {
            Call call = CURRENT.get();
            if (call == null) {
                call = new Call();
                CURRENT.set(call);
            }
            if (call.depth++ == 0) {
                call.started = System.nanoTime();
                call.self = self;
                call.first = first;
                call.second = second;
                call.third = third;
            }
        } catch (Throwable ignored) {
            // never in the way of the application
        }
    }

    public static void exitValue(Object result) {
        finish(result, null);
    }

    public static void failed(Throwable failure) {
        finish(null, failure);
    }

    private static void finish(Object result, Throwable failure) {
        try {
            Call call = CURRENT.get();
            if (call == null) {
                return;
            }
            if (--call.depth > 0) {
                return;
            }
            CURRENT.remove();
            long millis = Math.max(0, (System.nanoTime() - call.started) / 1_000_000);
            String[] what = describe(call);
            long status = failure != null ? statusOf(failure) : statusOf(result);
            String error = failure == null ? null : failure.getClass().getName() + (status >= 0 ? "" : ": " + failure.getMessage());
            RequestHook.call("http", what[0] + " " + what[1], millis, status, error);
        } catch (Throwable ignored) {
            // never in the way of the application
        }
    }

    private static String[] describe(Call call) {
        String method = "";
        String url = "";
        String host = "";
        Object[] all = {call.first, call.second, call.third};
        for (Object item : all) {
            if (item == null) {
                continue;
            }
            String type = item.getClass().getName();
            if (item instanceof URI) {
                url = item.toString();
            } else if (type.endsWith("HttpMethod") || type.endsWith("HttpMethod$Type")) {
                method = item.toString();
            } else if (type.endsWith("HttpHost")) {
                host = item.toString();
            } else if (text(item, "getMethod") != null) {
                method = text(item, "getMethod");
                String uri = text(item, "getRequestUri");
                if (uri == null) {
                    uri = text(item, "getUri");
                }
                if (uri == null) {
                    Object line = call(item, "getRequestLine");
                    uri = line == null ? null : text(line, "getUri");
                }
                if (uri != null) {
                    url = uri;
                }
            }
        }
        if (method.isEmpty() && call.self != null) {
            Object request = call(call.self, "request");
            if (request != null) {
                method = String.valueOf(text(request, "method"));
                Object link = call(request, "url");
                if (link != null) {
                    url = link.toString();
                }
            }
        }
        if (!url.contains("://") && !host.isEmpty()) {
            url = host + (url.startsWith("/") ? "" : "/") + url;
        }
        return new String[]{method.isEmpty() ? "HTTP" : method, clean(url)};
    }

    /** scheme://host:port/path only: no user name, no query, no fragment. */
    static String clean(String url) {
        try {
            URI uri = URI.create(url.trim());
            if (uri.getHost() != null) {
                return uri.getScheme() + "://" + uri.getHost() + (uri.getPort() >= 0 ? ":" + uri.getPort() : "") + (uri.getRawPath() == null ? "" : uri.getRawPath());
            }
        } catch (RuntimeException notAUri) {
            // fall through to the plain cut
        }
        int cut = url.indexOf('?');
        String shown = cut >= 0 ? url.substring(0, cut) : url;
        cut = shown.indexOf('#');
        shown = cut >= 0 ? shown.substring(0, cut) : shown;
        return shown.replaceAll("//[^/@]*@", "//");
    }

    private static long statusOf(Object value) {
        if (value == null) {
            return -1;
        }
        String type = value.getClass().getName();
        boolean answer = type.contains("Response") || type.contains("HttpStatus") || type.contains("HttpClientError")
                || type.contains("HttpServerError") || type.startsWith("okhttp3.");
        if (!answer) {
            return -1;
        }
        Object line = call(value, "getStatusLine");
        for (Object source : new Object[]{value, line}) {
            if (source == null) {
                continue;
            }
            for (String name : new String[]{"getStatusCodeValue", "getRawStatusCode", "getStatusCode", "getCode", "code"}) {
                Object found = call(source, name);
                if (found instanceof Number) {
                    return ((Number) found).longValue();
                }
                if (found != null && found.getClass().getName().contains("Http")) {
                    Object number = call(found, "value");
                    if (number instanceof Number) {
                        return ((Number) number).longValue();
                    }
                }
            }
        }
        return -1;
    }

    private static String text(Object target, String name) {
        Object value = call(target, name);
        return value == null ? null : value.toString();
    }

    private static Object call(Object target, String name) {
        try {
            Method method = target.getClass().getMethod(name);
            method.setAccessible(true);
            return method.invoke(target);
        } catch (Throwable absent) {
            return null;
        }
    }
}
