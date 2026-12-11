package dev.lupa.agent;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.logging.Handler;
import java.util.logging.LogRecord;

/**
 * Attaches the log lines an application writes while it serves a request to that request. A line is
 * taken only on the thread that serves the request, so lines of other threads and of other requests
 * never end up in the wrong place. Logback (the default of Spring Boot) and java.util.logging are
 * supported; nothing is changed about where the application's log goes.
 */
final class LogCapture {

    private static volatile boolean tried;

    private LogCapture() {
    }

    /** Looks for the application's loggers, once, using the class loader of the first request. */
    static void installOnce(ClassLoader loader) {
        if (tried) {
            return;
        }
        tried = true;
        try {
            installJul();
        } catch (Throwable ignored) {
            // no logging through the JDK
        }
        try {
            installLogback(loader);
        } catch (Throwable ignored) {
            // not logback, or a version that looks different
        }
    }

    private static void installJul() {
        java.util.logging.Logger.getLogger("").addHandler(new Handler() {
            @Override
            public void publish(LogRecord record) {
                try {
                    RequestHook.logLine(record.getLevel().getName(), record.getLoggerName(), new java.util.logging.SimpleFormatter().formatMessage(record));
                } catch (Throwable ignored) {
                    // logging must go on
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
    }

    private static void installLogback(ClassLoader loader) throws Exception {
        Class<?> factory = Class.forName("org.slf4j.LoggerFactory", true, loader);
        Object context = factory.getMethod("getILoggerFactory").invoke(null);
        if (!context.getClass().getName().startsWith("ch.qos.logback.classic.")) {
            return;
        }
        Class<?> appenderType = Class.forName("ch.qos.logback.core.Appender", true, loader);
        Class<?> eventType = Class.forName("ch.qos.logback.classic.spi.ILoggingEvent", true, loader);
        Method level = eventType.getMethod("getLevel");
        Method message = eventType.getMethod("getFormattedMessage");
        Method logger = eventType.getMethod("getLoggerName");
        InvocationHandler handler = (proxy, method, args) -> {
            String name = method.getName();
            if ("doAppend".equals(name) && args != null && args.length == 1) {
                try {
                    RequestHook.logLine(String.valueOf(level.invoke(args[0])), String.valueOf(logger.invoke(args[0])), String.valueOf(message.invoke(args[0])));
                } catch (Throwable ignored) {
                    // logging must go on
                }
                return null;
            }
            if ("getName".equals(name)) {
                return "lupa-requests";
            }
            if ("isStarted".equals(name)) {
                return Boolean.TRUE;
            }
            if ("toString".equals(name)) {
                return "lupa-requests";
            }
            if ("hashCode".equals(name)) {
                return System.identityHashCode(proxy);
            }
            if ("equals".equals(name)) {
                return proxy == args[0];
            }
            Class<?> returns = method.getReturnType();
            if (returns == boolean.class) {
                return Boolean.FALSE;
            }
            if (returns == int.class) {
                return 0;
            }
            if (returns == long.class) {
                return 0L;
            }
            return null;
        };
        Object appender = Proxy.newProxyInstance(loader, new Class<?>[] {appenderType}, handler);
        Object root = context.getClass().getMethod("getLogger", String.class).invoke(context, "ROOT");
        root.getClass().getMethod("addAppender", appenderType).invoke(root, appender);
    }
}
