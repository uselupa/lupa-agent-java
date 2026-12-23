package dev.lupa.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** A watch in a method that is already running says so until it captures something. */
class AlreadyRunningTest {

    private static Probe watch() {
        Probe probe = new Probe("p1", Probe.Kind.LINE, "shop.Worker", 12, List.of(), null, 10, 10, 60);
        probe.placedIn("run", new int[] {10, 20});
        probe.status(Probe.Status.ACTIVE, "");
        return probe;
    }

    private static List<StackTraceElement[]> stack(String type, String method, int line) {
        return List.<StackTraceElement[]>of(new StackTraceElement[] {new StackTraceElement("java.lang.Thread", "sleep", "Thread.java", 1),
                new StackTraceElement(type, method, "Worker.java", line)});
    }

    @Test
    void itSaysThatTheMethodIsRunningAndStopsSayingItAfterACapture() {
        Probe probe = watch();
        probe.checkRunning(stack("shop.Worker", "run", 15));
        assertEquals("the method run is running now; the watch starts at its next call", probe.note());
        probe.tryHit();
        assertEquals("", probe.note());
    }

    @Test
    void anotherMethodOrAnotherOverloadIsNotTheWatchedOne() {
        for (List<StackTraceElement[]> other : List.of(stack("shop.Worker", "stop", 15), stack("shop.Worker", "run", 40), stack("shop.Other", "run", 15))) {
            Probe probe = watch();
            probe.checkRunning(other);
            assertEquals("", probe.note());
        }
    }

    @Test
    void onlyTheFirstLookCounts() {
        Probe probe = watch();
        probe.checkRunning(List.of());
        probe.checkRunning(stack("shop.Worker", "run", 15));
        assertEquals("", probe.note(), "by then the running call already has the watch in it");
    }
}
