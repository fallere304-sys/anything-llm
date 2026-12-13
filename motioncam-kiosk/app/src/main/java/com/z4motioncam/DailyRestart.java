package com.z4motioncam;

import java.util.Calendar;

/**
 * When the daily restart at 05:00 Japan time (server time) is due. Pure Java.
 *
 * <p>The restart is owed by every process that was already running at 05:00 and stays owed until it
 * is done, so it is not lost when it cannot happen on the minute (the CPU was asleep, an update was
 * in progress, a clock correction jumped over 05:00). A process started after 05:00 owes nothing:
 * it is as fresh as a restart would make it, which also rules out a restart loop.
 */
final class DailyRestart {
    static final int HOUR = 5;
    /** A process that has only just started is left alone for this long. */
    static final long MIN_RUNNING_MS = 10 * 60_000L;
    /** A download or a released kiosk holds the restart back at most this long after 05:00. */
    static final long MAX_POSTPONE_MS = 60 * 60_000L;
    /** For this long after the restart, screens that come up by themselves stay dark. */
    static final long QUIET_AFTER_MS = 2 * 60_000L;

    private DailyRestart() {
    }

    /**
     * Whether this start is the one right after the daily restart. Both values are time since the phone
     * was started: it needs no clock, so it works before the server time is restored.
     *
     * @param restartedAtMs when the daily restart happened, 0 when never
     */
    static boolean justRestarted(long elapsedMs, long restartedAtMs) {
        long since = elapsedMs - restartedAtMs;
        return restartedAtMs > 0 && since >= 0 && since < QUIET_AFTER_MS;
    }

    /** The latest 05:00 Japan time that is not after {@code nowMs}. */
    static long latestFive(long nowMs) {
        Calendar c = Calendar.getInstance(ServerClock.JST);
        c.setTimeInMillis(nowMs);
        c.set(Calendar.HOUR_OF_DAY, HOUR);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        if (c.getTimeInMillis() > nowMs) c.add(Calendar.DAY_OF_MONTH, -1);
        return c.getTimeInMillis();
    }

    /** The name of the 05:00 that {@link #due} is about, as kept after a restart. */
    static String day(long nowMs) {
        return ServerClock.format("yyyyMMdd", latestFive(nowMs));
    }

    /**
     * @param lastDay {@link #day} of the last daily restart, "" when there was none
     * @param runningMs how long this process has run (monotonic, so clock corrections do not change it)
     */
    static boolean due(long nowMs, String lastDay, long runningMs) {
        if (nowMs < MonitorPolicy.MIN_VALID_WALL_MS || runningMs < MIN_RUNNING_MS) return false;
        // lastDay: a clock set back over 05:00 must not bring the same restart again.
        return runningMs > nowMs - latestFive(nowMs) && !day(nowMs).equals(lastDay);
    }

    /**
     * Whether a due restart has to wait.
     *
     * @param installing an update is being installed right now (ends by itself within minutes)
     * @param inUse an update is being downloaded or received, or the kiosk is opened for a person
     */
    static boolean postpone(long nowMs, boolean installing, boolean inUse) {
        return installing || (inUse && nowMs - latestFive(nowMs) < MAX_POSTPONE_MS);
    }
}
