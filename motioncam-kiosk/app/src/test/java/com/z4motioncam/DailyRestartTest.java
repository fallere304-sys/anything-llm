package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DailyRestartTest {
    /** 2026-09-28 20:00:00 UTC = 2026-09-29 05:00:00 Japan time. */
    private static final long FIVE = 1_790_625_600_000L;
    private static final long MIN = 60_000L;
    private static final long HOUR = 60 * MIN;
    private static final long DAY = 24 * HOUR;

    @Test
    public void latestFiveIsTodaysOrYesterdays() {
        assertEquals(FIVE, DailyRestart.latestFive(FIVE));
        assertEquals(FIVE, DailyRestart.latestFive(FIVE + DAY - 1));
        assertEquals(FIVE - DAY, DailyRestart.latestFive(FIVE - 1));
        assertEquals("20260929", DailyRestart.day(FIVE));
        assertEquals("20260928", DailyRestart.day(FIVE - 1));
    }

    @Test
    public void dueFromFiveForAProcessThatWasRunningThen() {
        String yesterday = DailyRestart.day(FIVE - DAY);
        assertFalse(DailyRestart.due(FIVE - 1, yesterday, 20 * HOUR));
        assertTrue(DailyRestart.due(FIVE, yesterday, 20 * HOUR));
    }

    @Test
    public void stillOwedWhenItCouldNotHappenOnTheMinute() {
        // Asleep, an update, or a clock correction that jumped over 05:00.
        assertTrue(DailyRestart.due(FIVE + 40 * MIN, "", 2 * HOUR));
        assertTrue(DailyRestart.due(FIVE + 12 * HOUR, "", 13 * HOUR));
    }

    @Test
    public void aProcessStartedAfterFiveOwesNothing() {
        // The phone was off at 05:00, or this is the process the restart itself started.
        assertFalse(DailyRestart.due(FIVE + 2 * HOUR, "", HOUR));
        assertFalse(DailyRestart.due(FIVE + 12 * HOUR, "", 11 * HOUR));
        assertFalse(DailyRestart.due(FIVE + 20 * MIN, "", 20 * MIN - 1_000));
    }

    @Test
    public void onceForEachFiveEvenWhenTheClockGoesBack() {
        String done = DailyRestart.day(FIVE);
        assertFalse(DailyRestart.due(FIVE + 30 * MIN, done, 2 * HOUR));
        assertFalse(DailyRestart.due(FIVE, done, 20 * MIN)); // set back and passing 05:00 again
        assertTrue(DailyRestart.due(FIVE + DAY, done, DAY));
    }

    @Test
    public void everyDayForAWeek() {
        String last = "";
        long started = FIVE - 3 * HOUR;
        int restarts = 0;
        for (long now = started; now < FIVE + 7 * DAY; now += 15_000L) {
            if (!DailyRestart.due(now, last, now - started)) continue;
            last = DailyRestart.day(now);
            started = now + 5_000L;
            now = started;
            restarts++;
        }
        assertEquals(7, restarts);
    }

    @Test
    public void screensStayDarkOnlyShortlyAfterTheRestart() {
        long at = 50 * 3600_000L; // time since the phone was started
        assertTrue(DailyRestart.justRestarted(at, at));
        assertTrue(DailyRestart.justRestarted(at + DailyRestart.QUIET_AFTER_MS - 1, at));
        assertFalse(DailyRestart.justRestarted(at + DailyRestart.QUIET_AFTER_MS, at));
        assertFalse(DailyRestart.justRestarted(30_000L, at)); // the phone was restarted since
        assertFalse(DailyRestart.justRestarted(30_000L, 0)); // never restarted
    }

    @Test
    public void notRightAfterAStartOrWithAnUnsetClock() {
        assertFalse(DailyRestart.due(FIVE + MIN, "", DailyRestart.MIN_RUNNING_MS - 1));
        assertTrue(DailyRestart.due(FIVE + MIN, "", DailyRestart.MIN_RUNNING_MS));
        assertFalse(DailyRestart.due(20 * HOUR, "", 2 * DAY)); // 1970-01-02 05:00 Japan time
    }

    @Test
    public void postponedWhileAnUpdateOrAPersonNeedsTheApp() {
        assertFalse(DailyRestart.postpone(FIVE, false, false));
        assertTrue(DailyRestart.postpone(FIVE, false, true));
        assertFalse(DailyRestart.postpone(FIVE + DailyRestart.MAX_POSTPONE_MS, false, true));
        // Never in the middle of an installation.
        assertTrue(DailyRestart.postpone(FIVE + DailyRestart.MAX_POSTPONE_MS, true, false));
    }
}
