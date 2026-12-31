package net.shiroha233.roadweaver.core.metrics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldgenPerfTest {
    @BeforeEach
    void enable() {
        WorldgenPerf.setEnabled(true);
        WorldgenPerf.reset();
    }

    @AfterEach
    void disable() {
        WorldgenPerf.setEnabled(false);
        WorldgenPerf.reset();
    }

    @Test
    void disabledProbesRecordNothing() {
        WorldgenPerf.setEnabled(false);
        assertEquals(0L, WorldgenPerf.start());
        WorldgenPerf.stop(WorldgenPerf.Timer.PLAN_COMPILE, WorldgenPerf.start());
        WorldgenPerf.count(WorldgenPerf.Counter.PLAN_HITS);
        assertEquals(0L, WorldgenPerf.timerCount(WorldgenPerf.Timer.PLAN_COMPILE));
        assertEquals(0L, WorldgenPerf.counterValue(WorldgenPerf.Counter.PLAN_HITS));
    }

    @Test
    void bucketsAreMonotonicAndUpperBoundsCoverValues() {
        int previous = -1;
        for (long ns = 0; ns < 2_000_000L; ns += ns < 1000 ? 1 : 997) {
            int bucket = WorldgenPerf.bucketOf(ns);
            assertTrue(bucket >= previous);
            previous = bucket;
            long upper = WorldgenPerf.bucketUpperBoundNs(bucket);
            assertTrue(upper > ns || (ns < 4 && upper >= ns));
            if (ns >= 8) {
                assertTrue(upper <= ns * 1.26 + 1);
            }
        }
        assertTrue(WorldgenPerf.bucketOf(Long.MAX_VALUE) < 256);
    }

    @Test
    void quantilesSeeTheSlowTail() throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            long token = WorldgenPerf.start();
            if (i >= 95) {
                Thread.sleep(5);
            }
            WorldgenPerf.stop(WorldgenPerf.Timer.PLAN_COMPILE, token);
        }
        assertEquals(100L, WorldgenPerf.timerCount(WorldgenPerf.Timer.PLAN_COMPILE));
        assertTrue(WorldgenPerf.quantileNs(WorldgenPerf.Timer.PLAN_COMPILE, 0.50) < 2_000_000L);
        assertTrue(WorldgenPerf.quantileNs(WorldgenPerf.Timer.PLAN_COMPILE, 0.99) >= 4_000_000L);
        assertEquals(0L, WorldgenPerf.quantileNs(WorldgenPerf.Timer.PF_DECORATIONS, 0.5));
    }

    @Test
    void dumpReportsDerivedValues() {
        WorldgenPerf.add(WorldgenPerf.Counter.PLAN_HITS, 3L);
        WorldgenPerf.add(WorldgenPerf.Counter.PLAN_MISSES, 1L);
        WorldgenPerf.add(WorldgenPerf.Counter.PF_ROAD_SEGMENTS_TOTAL, 5000L);
        WorldgenPerf.add(WorldgenPerf.Counter.PF_SLICE_SEGMENTS, 50L);
        String dump = WorldgenPerf.dump("gauge=1");
        assertTrue(dump.contains("75.0%"));
        assertTrue(dump.contains("100.0x"));
        assertTrue(dump.contains("gauge=1"));
    }
}
