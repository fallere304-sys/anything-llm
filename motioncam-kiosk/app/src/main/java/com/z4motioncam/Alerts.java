package com.z4motioncam;

import java.util.HashMap;
import java.util.Map;

/** Decides which warnings are worth a mail. Pure logic. */
final class Alerts {
    static final long REPEAT_MS = 60 * 60_000L;
    static final int LOW_PCT = 30;
    static final int RECOVERED_PCT = 40;

    private final Map<String, Long> last = new HashMap<>();
    private boolean lowReported;

    /** At most one mail of a kind per hour. */
    synchronized boolean allow(String kind, long nowMs) {
        Long at = last.get(kind);
        if (at != null && nowMs - at < REPEAT_MS) return false;
        last.put(kind, nowMs);
        return true;
    }

    /** Whether the current low battery was already reported; kept over the daily restart. */
    synchronized boolean lowReported() {
        return lowReported;
    }

    synchronized void restoreLowReported(boolean reported) {
        lowReported = reported;
    }

    /** Once when the battery gets low; again only after it has recovered. */
    synchronized String lowBattery(int pct) {
        if (pct < 0) return null;
        if (pct >= RECOVERED_PCT) lowReported = false;
        if (pct > LOW_PCT || lowReported) return null;
        lowReported = true;
        return "電池の残りが" + pct + "%です。充電器・ケーブルを確認してください";
    }
}
