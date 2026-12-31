package net.shiroha233.roadweaver.planning;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlanCoverageTrackerTest {
    @Test
    void firstRoundHasNoOverlap() {
        PlanCoverageTracker t = new PlanCoverageTracker();
        assertEquals(0, t.record(0, 0, 1023, 1023));
        assertEquals(1, t.rounds());
    }

    @Test
    void identicalRoundIsFullyOverlapped() {
        PlanCoverageTracker t = new PlanCoverageTracker();
        t.record(0, 0, 1023, 1023);
        assertEquals(100, t.record(0, 0, 1023, 1023));
    }

    @Test
    void shiftedRoundIsPartiallyOverlapped() {
        PlanCoverageTracker t = new PlanCoverageTracker();
        t.record(0, 0, 1023, 1023);
        int pct = t.record(512, 0, 1535, 1023);
        assertTrue(pct > 0 && pct < 100, "pct=" + pct);
    }

    @Test
    void negativeCoordinatesAreHandled() {
        PlanCoverageTracker t = new PlanCoverageTracker();
        t.record(-1024, -1024, -1, -1);
        assertEquals(100, t.record(-1024, -1024, -1, -1));
    }

    @Test
    void clearResets() {
        PlanCoverageTracker t = new PlanCoverageTracker();
        t.record(0, 0, 255, 255);
        t.clear();
        assertEquals(0, t.rounds());
        assertEquals(0, t.coveredCells());
    }
}
