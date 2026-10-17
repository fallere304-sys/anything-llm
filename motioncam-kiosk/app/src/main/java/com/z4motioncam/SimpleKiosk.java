package com.z4motioncam;

/**
 * The simple kiosk, which needs no PC and no device ownership: the app is chosen as the home app,
 * and screen pinning (startLockTask without an allow-list) keeps the user inside it. Pure logic.
 *
 * Its limits are the platform's: a pinned screen can be left with a system gesture, and nothing is
 * restricted. The PIN only protects this app's own management screen.
 */
final class SimpleKiosk {
    /**
     * Screen pinning asks the user to confirm every time, so the app must not ask over and over: after
     * a request it waits this long before it asks again by itself (a button asks at any time).
     */
    static final long REPROMPT_MS = 30 * 60_000L;

    enum Readiness {
        /** Screen pinning is allowed in the settings and this app is the home app. */
        READY,
        /** "Screen pinning" is off in the device settings: the pin request would do nothing. */
        NEED_PINNING_SETTING,
        /** Another launcher is the home app: the home button leaves the kiosk. */
        NEED_HOME,
        NEED_BOTH
    }

    private SimpleKiosk() {}

    /**
     * @param pinningSettingOn the device's screen-pinning switch, or null if it cannot be read (then it is
     *                         assumed to be on: better to try and let the system answer than to block the user)
     * @param homeIsThisApp    the default home app is this app
     */
    static Readiness readiness(Boolean pinningSettingOn, boolean homeIsThisApp) {
        boolean pinningOk = pinningSettingOn == null || pinningSettingOn;
        if (pinningOk && homeIsThisApp) return Readiness.READY;
        if (!pinningOk && !homeIsThisApp) return Readiness.NEED_BOTH;
        return pinningOk ? Readiness.NEED_HOME : Readiness.NEED_PINNING_SETTING;
    }

    /** Whether a screen that comes to the front may ask for screen pinning by itself now. */
    static boolean shouldPrompt(long now, long lastPrompt, boolean pinned, boolean released) {
        if (pinned || released) return false;
        if (lastPrompt <= 0) return true;
        // A clock set back (lastPrompt in the future) must not silence the request for longer than the period.
        if (lastPrompt > now) return true;
        return now - lastPrompt >= REPROMPT_MS;
    }

    /** How the user leaves screen pinning with the system gesture (shown as a notice at setup). */
    static String exitHint(int sdk) {
        if (sdk >= 29) return "画面下から上へスワイプして長押し（3 ボタンの機種は「戻る」と「履歴」を同時に長押し）";
        return "「戻る」と「履歴」ボタンを同時に長押し";
    }
}
