package com.z4motioncam;

/**
 * Notices a power supply that is too weak: the system says "charging" while the battery goes down.
 * Pure logic; fed once a minute.
 */
final class DrainWatch {
    static final long WINDOW_MS = 30 * 60_000L;
    static final int DROP_PCT = 3;

    private long since = -1;
    private int from;

    /** @return a warning to record, or null. At most one warning per window. */
    String observe(long nowMs, int pct, boolean charging) {
        if (!charging || pct < 0) {
            since = -1;
            return null;
        }
        if (since < 0 || pct > from) {
            since = nowMs;
            from = pct;
            return null;
        }
        if (nowMs - since < WINDOW_MS) return null;
        int drop = from - pct;
        long minutes = (nowMs - since) / 60_000;
        since = nowMs;
        from = pct;
        if (drop < DROP_PCT) return null;
        return "充電中なのに電池が減っています（" + minutes + "分で" + drop + "%、残り" + pct
                + "%）。充電器・ケーブル・差し込み口を確認してください";
    }
}
