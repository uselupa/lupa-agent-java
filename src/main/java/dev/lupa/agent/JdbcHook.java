package dev.lupa.agent;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Receives the database calls the instrumented JDBC classes make. A call is recorded once, by the outermost
 * statement on the thread, so a connection pool's wrapper and the driver beneath it count as one. Only the
 * text of the SQL is kept, as the application wrote it with its placeholders; the values bound to them are
 * never read.
 */
public final class JdbcHook {

    private static final class Call {
        int depth;
        long started;
        String sql;
        String kind;
    }

    private static final ThreadLocal<Call> CURRENT = new ThreadLocal<>();
    private static final Map<Object, String> PREPARED = Collections.synchronizedMap(new WeakHashMap<>());

    private JdbcHook() {
    }

    /** A connection returned a prepared statement made from this SQL. */
    public static void prepared(Object statement, Object sql) {
        try {
            if (statement != null && sql instanceof String) {
                PREPARED.put(statement, (String) sql);
            }
        } catch (Throwable ignored) {
            // never in the way of the application
        }
    }

    public static void enter(Object statement, Object sql, String kind) {
        try {
            Call call = CURRENT.get();
            if (call == null) {
                call = new Call();
                CURRENT.set(call);
            }
            if (call.depth++ == 0) {
                call.started = System.nanoTime();
                call.kind = kind;
                call.sql = sql instanceof String ? (String) sql : statement == null ? null : PREPARED.get(statement);
            }
        } catch (Throwable ignored) {
            // never in the way of the application
        }
    }

    public static void exit() {
        finish(-1, null);
    }

    public static void exitCount(long rows) {
        finish(rows, null);
    }

    public static void failed(Throwable failure) {
        finish(-1, failure == null ? "failed" : failure.getClass().getName() + ": " + failure.getMessage());
    }

    private static void finish(long rows, String error) {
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
            RequestHook.call(call.kind, call.sql, millis, rows, error);
        } catch (Throwable ignored) {
            // never in the way of the application
        }
    }
}
