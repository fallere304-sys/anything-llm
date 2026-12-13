package com.z4motioncam;

/**
 * Why a session ended. Android does not say who switched the phone off, so everything here that is not
 * certain says "推定" (estimated) and comes from what was seen just before. Pure Java.
 */
final class EndReason {
    static final String POWER_MENU = "端末の操作（電源メニュー）で電源オフ・再起動（推定）";
    static final String SHUTDOWN_BATTERY = "電池切れによる電源オフ（推定）";
    static final String SHUTDOWN_HEAT = "過熱による自動シャットダウン（推定）";
    static final String SHUTDOWN_OTHER = "電源オフ・再起動（原因は特定できません）";
    static final String BUTTON_HELD = "電源ボタンの長押しの直後に停止（端末の操作で強制的に電源オフ。推定）";
    static final String MENU_OFF = "端末の操作（電源メニュー）で電源オフ（推定）";
    static final String MENU_REBOOT = "端末の操作（電源メニュー）で再起動（推定）";
    static final String OTHER_REBOOT = "再起動（原因は特定できません）";
    static final String LOSS_AFTER_SCREEN_ON =
            "突然の電源断（直前に画面が点灯。電源ボタンが押された可能性はありますが特定できません）";
    static final String LOSS_BATTERY = "電池切れで停止（推定。終了通知なし）";
    static final String LOSS_HEAT = "過熱で停止（推定。終了通知なし）";
    static final String APP_UPDATED = "アプリの更新のため再起動";
    static final String APP_CRASHED = "アプリの異常終了（クラッシュ）";

    // The short answer to "did a person switch the power off by operating the device?"
    static final String WHO_YES = "はい（推定）";
    static final String WHO_NO = "いいえ（推定）";
    static final String WHO_AUTO = "いいえ（自動の再起動）";
    static final String WHO_APP = "いいえ（アプリだけの停止）";
    static final String WHO_UNKNOWN = "不明";
    /** A stop of the app alone is worth a mail only when monitoring was away this long. */
    static final long APP_MAIL_MINUTES = 5;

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
        return onShutdownNotice(now, menuAgoMs, "");
    }

    /** @param request the property sys.shutdown.requested ("0..." off, "1..." restart), "" if unknown */
    static String onShutdownNotice(UptimeLog.Snapshot now, long menuAgoMs, String request) {
        boolean off = request != null && request.startsWith("0");
        boolean reboot = request != null && request.startsWith("1");
        if (menuAgoMs >= 0 && menuAgoMs <= MENU_MS) return off ? MENU_OFF : reboot ? MENU_REBOOT : POWER_MENU;
        // The system does not restart a phone for an empty battery or heat: it switches it off.
        if (reboot) return OTHER_REBOOT;
        if (empty(now)) return SHUTDOWN_BATTERY;
        if (now.tempC >= HOT_C) return SHUTDOWN_HEAT;
        return SHUTDOWN_OTHER;
    }

    /**
     * The phone stopped without a word; {@code last} is from the last heartbeat.
     *
     * @param menuJustOpened the power menu had just come up and the phone was not seen alive long after
     */
    static String afterSilentStop(UptimeLog.Snapshot last, boolean menuJustOpened) {
        return afterSilentStop(last, menuJustOpened, false);
    }

    /** @param screenJustCameOn nothing known had lit the screen shortly before (dark screen held) */
    static String afterSilentStop(UptimeLog.Snapshot last, boolean menuJustOpened, boolean screenJustCameOn) {
        if (menuJustOpened) return BUTTON_HELD;
        if (empty(last)) return LOSS_BATTERY;
        if (last.tempC >= HOT_C) return LOSS_HEAT;
        if (screenJustCameOn) return LOSS_AFTER_SCREEN_ON;
        return UptimeLog.END_POWER_LOSS;
    }

    /** The app stopped while the phone kept running. */
    static String appStopped(boolean updated, boolean crashed) {
        if (updated) return APP_UPDATED;
        return crashed ? APP_CRASHED : UptimeLog.END_APP_KILLED;
    }

    /** One of the WHO_ answers. Anything not recognised (older records too) is {@link #WHO_UNKNOWN}. */
    static String who(String reason) {
        switch (reason) {
            case POWER_MENU:
            case MENU_OFF:
            case MENU_REBOOT:
            case BUTTON_HELD:
                return WHO_YES;
            case SHUTDOWN_BATTERY:
            case SHUTDOWN_HEAT:
            case LOSS_BATTERY:
            case LOSS_HEAT:
                return WHO_NO;
            case UptimeLog.END_DAILY:
                return WHO_AUTO;
            case UptimeLog.END_STOP:
            case UptimeLog.END_APP_KILLED:
            case APP_UPDATED:
            case APP_CRASHED:
                return WHO_APP;
            default:
                return WHO_UNKNOWN;
        }
    }

    /** A word or two to go with the answer. */
    static String cause(String reason) {
        switch (reason) {
            case POWER_MENU:
                return "電源メニュー";
            case MENU_OFF:
                return "電源メニューで電源オフ";
            case MENU_REBOOT:
                return "電源メニューで再起動";
            case OTHER_REBOOT:
                return "原因不明の再起動";
            case LOSS_AFTER_SCREEN_ON:
                return "直前に画面が点灯";
            case BUTTON_HELD:
                return "電源ボタン長押し";
            case SHUTDOWN_BATTERY:
            case LOSS_BATTERY:
                return "電池切れ";
            case SHUTDOWN_HEAT:
            case LOSS_HEAT:
                return "過熱";
            case UptimeLog.END_POWER_LOSS:
                return "突然の電源断";
            case UptimeLog.END_DAILY:
                return "毎日05:00";
            case APP_UPDATED:
                return "アプリの更新";
            case APP_CRASHED:
                return "アプリの異常終了";
            case UptimeLog.END_APP_KILLED:
                return "アプリの強制終了";
            case UptimeLog.END_STOP:
                return "アプリの停止";
            default:
                return "原因不明の電源オフ";
        }
    }

    /** Expected ends that are no news. */
    static boolean planned(String reason) {
        return UptimeLog.END_DAILY.equals(reason) || APP_UPDATED.equals(reason);
    }

    static boolean needsMail(String reason, long offMinutes) {
        if (planned(reason) || UptimeLog.END_STOP.equals(reason)) return false;
        return !WHO_APP.equals(who(reason)) || offMinutes >= APP_MAIL_MINUTES;
    }

    /** @param minutes how long nothing ran, negative when the clock does not tell */
    static String offText(long minutes) {
        if (minutes < 0) return "不明";
        if (minutes < 1) return "1分未満";
        if (minutes < 60) return "約" + minutes + "分";
        if (minutes < 24 * 60) return "約" + minutes / 60 + "時間" + minutes % 60 + "分";
        return "約" + minutes / (24 * 60) + "日" + minutes / 60 % 24 + "時間";
    }
}
