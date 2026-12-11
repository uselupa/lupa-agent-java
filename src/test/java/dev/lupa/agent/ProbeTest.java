package dev.lupa.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class ProbeTest {
    private static Probe active(int maxHits, int perSecond, long ttlSeconds) {
        Probe probe = new Probe("p1", Probe.Kind.LINE, "shop.OrderService", 12, List.of(), null, maxHits, perSecond, ttlSeconds);
        probe.status(Probe.Status.ACTIVE, "");
        return probe;
    }

    @Test
    void aWatchEndsAfterItsNumberOfHits() {
        Probe probe = active(3, 100, 60);
        assertTrue(probe.tryHit());
        assertTrue(probe.tryHit());
        assertTrue(probe.tryHit());
        assertFalse(probe.tryHit());
        assertEquals(3, probe.hits());
        assertEquals(Probe.Status.EXPIRED, probe.status());
    }

    @Test
    void aWatchReportsNoMoreThanItsRateInOneSecond() {
        Probe probe = active(1000, 5, 60);
        int reported = 0;
        long end = System.currentTimeMillis() + 300;
        while (System.currentTimeMillis() < end) {
            if (probe.tryHit()) {
                reported++;
            }
        }
        // 300 ms touch one second or two
        assertTrue(reported >= 5 && reported <= 10, reported + " reported");
        assertTrue(probe.skipped() > 0);
        assertEquals(Probe.Status.ACTIVE, probe.status());
    }

    @Test
    void aWatchEndsWhenItsTimeIsUp() throws InterruptedException {
        Probe probe = active(10, 100, 1);
        assertTrue(probe.tryHit());
        Thread.sleep(1100);
        assertFalse(probe.tryHit());
        assertEquals(Probe.Status.EXPIRED, probe.status());
    }

    @Test
    void anEndedWatchStaysEnded() {
        Probe probe = active(1, 100, 60);
        probe.tryHit();
        probe.tryHit();
        probe.status(Probe.Status.ACTIVE, "again");
        assertEquals(Probe.Status.EXPIRED, probe.status());
    }

    @Test
    void locationsUseTheSimpleClassName() {
        Probe probe = active(1, 1, 60);
        assertEquals("OrderService:12", probe.location());
        assertEquals("OrderService:15", probe.locationAt(15));
        assertEquals("Outer$Inner", Probe.simpleName("shop.Outer$Inner"));
    }

    @Test
    void requestsThatMakeNoSenseAreRefusedWithASentence() {
        ProbeService service = new ProbeService(new ProbeRegistry());
        assertThrows(ProbeService.Refused.class, () -> service.create("line", "not a class", 5, List.of(), null, null, null, null));
        assertThrows(ProbeService.Refused.class, () -> service.create("line", "shop.Orders", 0, List.of(), null, null, null, null));
        assertThrows(ProbeService.Refused.class, () -> service.create("sideways", "shop.Orders", 5, List.of(), null, null, null, null));
        assertThrows(ProbeService.Refused.class, () -> service.create("line", "java.lang.String", 5, List.of(), null, null, null, null));
        assertThrows(ProbeService.Refused.class, () -> service.create("line", "shop.Orders", 5, 200, List.of(), null, null, null, null));
        assertThrows(ProbeService.Refused.class, () -> service.create("line", "shop.Orders", 5, List.of("a + b"), null, null, null, null));
        assertThrows(ProbeService.Refused.class, () -> service.create("exception", "shop.Orders", 0, List.of(), null, null, "a > 1", null));
    }
}
