package dev.lupa.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The stack trace kept with a failed request holds the real cause, however deep the web container's own stack is. */
class RequestStackTest {

    private static void deep(int left, Runnable then) {
        if (left == 0) {
            then.run();
        } else {
            deep(left - 1, then);
        }
    }

    private static Throwable failure(int depth) {
        try {
            deep(depth, () -> {
                try {
                    deep(depth, () -> {
                        throw new IllegalArgumentException("unknown coupon");
                    });
                } catch (IllegalArgumentException cause) {
                    throw new IllegalStateException("request failed", cause);
                }
            });
            throw new AssertionError();
        } catch (IllegalStateException failed) {
            return failed;
        }
    }

    @Test
    void aLongStackKeepsItsCause() {
        String text = RequestHook.stack(failure(200), 6000);
        assertTrue(text.length() <= 6000, text.length() + "");
        assertTrue(text.startsWith("java.lang.IllegalStateException: request failed\n\tat "), text);
        assertTrue(text.contains("Caused by: java.lang.IllegalArgumentException: unknown coupon\n\tat "), text);
        assertTrue(text.contains("frames left out"), text);
    }

    @Test
    void aShortStackIsKeptAsItIs() {
        Throwable failure = new IllegalStateException("small");
        failure.setStackTrace(new StackTraceElement[] {new StackTraceElement("shop.A", "b", "A.java", 3)});
        assertEquals("java.lang.IllegalStateException: small" + System.lineSeparator() + "\tat shop.A.b(A.java:3)" + System.lineSeparator(),
                RequestHook.stack(failure, 6000));
    }
}
