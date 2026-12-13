package com.z4motioncam;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DailyRestartTest {
    /** 2026-09-28 20:00:00 UTC = 2026-09-29 05:00:00 Japan time. */
    private static final long FIVE = 1_790_625_600_000L;
    private static final long LONG = 24 * 3600_000L;

    @Test
    public void dueFromFiveForHalfAnHour() {
        assertFalse(DailyRestart.due(FIVE - 1, "", LONG));
        assertTrue(DailyRestart.due(FIVE, "", LONG));
        assertTrue(DailyRestart.due(FIVE + DailyRestart.WINDOW_MS - 1, "", LONG));
        assertFalse(DailyRestart.due(FIVE + DailyRestart.WINDOW_MS, "", LONG));
        assertFalse(DailyRestart.due(FIVE + 12 * 3600_000L, "", LONG));
    }

    @Test
    public void onceADayOnly() {
        String done = DailyRestart.day(FIVE);
        assertFalse(DailyRestart.due(FIVE + 60_000, done, LONG));
        assertTrue(DailyRestart.due(FIVE + 24 * 3600_000L, done, LONG));
    }

    @Test
    public void notRightAfterAStartOrWithAnUnsetClock() {
        assertFalse(DailyRestart.due(FIVE, "", DailyRestart.MIN_RUNNING_MS - 1));
        assertTrue(DailyRestart.due(FIVE, "", DailyRestart.MIN_RUNNING_MS));
        assertFalse(DailyRestart.due(20 * 3600_000L, "", LONG)); // 1970-01-02 05:00 Japan time
    }
}
