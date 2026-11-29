package com.z4motioncam;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * What the kiosk switches on, decided per Android version (Android 5.x = API 21/22 lacks the
 * status-bar and keyguard switches that API 23 added). Pure logic.
 */
final class KioskPolicy {
    /** Lock task mode (device owner whitelist, startLockTask): API 21. */
    final boolean lockTask;
    /** DevicePolicyManager.setStatusBarDisabled: API 23. On Android 5 the lock task mode itself hides the bar. */
    final boolean statusBarDisabled;
    /** DevicePolicyManager.setKeyguardDisabled: API 23. On Android 5 the lock screen must be set to "none" by hand. */
    final boolean keyguardDisabled;

    private KioskPolicy(int sdk) {
        lockTask = sdk >= 21;
        statusBarDisabled = sdk >= 23;
        keyguardDisabled = sdk >= 23;
    }

    static KioskPolicy forApi(int sdk) {
        return new KioskPolicy(sdk);
    }

    /** User restrictions set while the kiosk is on (UserManager keys). */
    static final List<String> RESTRICTIONS = Collections.unmodifiableList(Arrays.asList(
            "no_install_unknown_sources", "no_add_user"));

    /**
     * Restrictions that must never be set: accounts have to be re-addable, adb has to keep updating
     * the app, and a factory reset is the last way out when the PIN is forgotten.
     */
    static final List<String> NEVER = Collections.unmodifiableList(Arrays.asList(
            "no_modify_accounts", "no_install_apps", "no_debugging_features", "no_factory_reset"));

    /** How the service's "keep the app in front" check behaves. */
    enum KeepFrontMode {
        /** Not a kiosk: as before. */
        NORMAL,
        /** Locked: other apps cannot cover the app, so only a sleeping screen is worth reacting to. */
        SCREEN_OFF_ONLY,
        /** Temporarily released (settings screens are open): leave everything alone until it ends. */
        SUSPENDED
    }

    /**
     * @param pinned the app is in lock task mode now. When the kiosk is on but the screen is not pinned
     *               (a simple kiosk that the user left by the system gesture, or one not yet confirmed), other apps
     *               can cover the app, so the normal bring-to-front applies.
     */
    static KeepFrontMode keepFrontMode(boolean kioskEnabled, boolean released, boolean pinned) {
        if (!kioskEnabled) return KeepFrontMode.NORMAL;
        if (released) return KeepFrontMode.SUSPENDED;
        return pinned ? KeepFrontMode.SCREEN_OFF_ONLY : KeepFrontMode.NORMAL;
    }
}
