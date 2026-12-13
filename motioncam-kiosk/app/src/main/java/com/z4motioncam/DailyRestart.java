package com.z4motioncam;

import java.util.Calendar;

/** When the daily restart at 05:00 Japan time (server time) is due. Pure Java. */
final class DailyRestart {
    static final int HOUR = 5;
    /** Only shortly after 05:00: a phone that was off at that time does not restart later in the day. */
    static final long WINDOW_MS = 30 * 60_000L;
    /** A process that has just started is as fresh as a restart would make it. */
    static final long MIN_RUNNING_MS = 10 * 60_000L;

    private DailyRestart() {
    }

    /** The Japan calendar day of {@code nowMs}, as kept after a restart. */
    static String day(long nowMs) {
        return ServerClock.format("yyyyMMdd", nowMs);
    }

    /**
     * @param lastDay {@link #day} of the last daily restart, "" when there was none
     * @param runningMs how long this process has run
     */
    static boolean due(long nowMs, String lastDay, long runningMs) {
        if (nowMs < MonitorPolicy.MIN_VALID_WALL_MS || runningMs < MIN_RUNNING_MS) return false;
        Calendar c = Calendar.getInstance(ServerClock.JST);
        c.setTimeInMillis(nowMs);
        c.set(Calendar.HOUR_OF_DAY, HOUR);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        long since = nowMs - c.getTimeInMillis();
        return since >= 0 && since < WINDOW_MS && !day(nowMs).equals(lastDay);
    }
}
