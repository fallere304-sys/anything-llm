package com.z4motioncam;

/**
 * Why a session ended. Android does not say who switched the phone off, so everything here that is not
 * certain says "推定" (estimated) and comes from what was seen just before. Pure Java.
 */
final class EndReason {
    static final String POWER_MENU = "端末の操作（電源メニュー）で電源オフ・再起動（推定）";
    static final String SHUTDOWN_BATTERY = "電池切れによる電源オフ（推定）";
    static final String SHUTDOWN_HEAT = "過熱による自動シャットダウン（推定）";
    static final String SHUTDOWN_OTHER = "電源オフ・再起動（電源メニューは開かれていません。原因は特定できません）";
    static final String LOSS_BATTERY = "電池切れで停止（推定。終了通知なし）";
    static final String LOSS_HEAT = "過熱で停止（推定。終了通知なし）";
    static final String APP_UPDATED = "アプリの更新のため再起動";
    static final String APP_CRASHED = "アプリの異常終了（クラッシュ）";

    /** At or below this charge, without external power, the battery is taken to be the reason. */
    static final int EMPTY_PCT = 3;
    static final float HOT_C = 55f;
    /** The power menu counts when it was opened this recently before the shutdown notice. */
    static final long MENU_MS = 60_000L;

    private EndReason() {
    }

    private static boolean empty(UptimeLog.Snapshot s) {
        return s.batteryPct >= 0 && s.batteryPct <= EMPTY_PCT && "未接続".equals(s.power);
    }

    /**
     * The system announced a shutdown.
     *
     * @param menuAgoMs time since the power menu was last opened, negative when it was not
     */
    static String onShutdownNotice(UptimeLog.Snapshot now, long menuAgoMs) {
        if (menuAgoMs >= 0 && menuAgoMs <= MENU_MS) return POWER_MENU;
        if (empty(now)) return SHUTDOWN_BATTERY;
        if (now.tempC >= HOT_C) return SHUTDOWN_HEAT;
        return SHUTDOWN_OTHER;
    }

    /** The phone stopped without a word; {@code last} is from the last heartbeat. */
    static String afterSilentStop(UptimeLog.Snapshot last) {
        if (empty(last)) return LOSS_BATTERY;
        if (last.tempC >= HOT_C) return LOSS_HEAT;
        return UptimeLog.END_POWER_LOSS;
    }

    /** The app stopped while the phone kept running. */
    static String appStopped(boolean updated, boolean crashed) {
        if (updated) return APP_UPDATED;
        return crashed ? APP_CRASHED : UptimeLog.END_APP_KILLED;
    }
}
