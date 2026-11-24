package com.z4motioncam;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

/**
 * Kiosk mode (a dedicated device), in two forms:
 * <ul>
 * <li><b>Full</b>: this app is the device owner (set once with adb). Lock task mode without a prompt, a fixed
 * home screen, user restrictions, and (Android 6+) no status bar / keyguard.</li>
 * <li><b>Simple</b>: no PC, no device ownership. The app is chosen as the home app and asks for screen pinning
 * (the system asks the user to confirm). Nothing is restricted and the pinning can be left with a system
 * gesture; the PIN only protects the management screen of this app.</li>
 * </ul>
 * Both need a PIN. Without either, nothing here changes how the app behaves. The state lives in its own
 * preferences file, which no web endpoint can reach (the LAN and remote settings API only touches the keys
 * listed in {@link SettingsSpec}).
 */
final class Kiosk {
    private static final String TAG = "Kiosk";
    private static final String PREFS = "kiosk";
    private static final String K_ENABLED = "enabled";
    /** "simple" or "full". Missing = full: a kiosk set up by 1.12 has no such key. */
    private static final String K_MODE = "mode";
    private static final String K_PIN = "pin";
    private static final String K_FAIL = "fail";
    private static final String K_LOCKED_UNTIL = "locked_until";
    private static final String K_RELEASED_UNTIL = "released_until";
    private static final String K_LAST_PIN_REQUEST = "last_pin_request";
    /** While an update is being installed (see {@link KioskUpdateGate}). */
    private static final String K_UPDATE_UNTIL = "update_until";
    private static final String K_UPDATE_STARTED = "update_started";
    /** "unknown sources" was "0" before the update window turned it on (Android 7.1 and older), else absent. */
    private static final String K_PREV_UNKNOWN_SOURCES = "prev_unknown_sources";

    static final String STATE_OFF = "off";
    static final String STATE_ON = "on";
    static final String STATE_RELEASED = "released";

    private Kiosk() {}

    static final class PinCheck {
        final PinLockout.Result result;
        final long lockRemainingMs;
        final int attemptsLeft;

        PinCheck(PinLockout.Result result, long lockRemainingMs, int attemptsLeft) {
            this.result = result;
            this.lockRemainingMs = lockRemainingMs;
            this.attemptsLeft = attemptsLeft;
        }
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static DevicePolicyManager dpm(Context c) {
        return (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
    }

    private static ComponentName admin(Context c) {
        return new ComponentName(c, AdminReceiver.class);
    }

    private static ComponentName home(Context c) {
        return new ComponentName(c, KioskHomeActivity.class);
    }

    // ---- state ----

    static boolean isDeviceOwner(Context c) {
        DevicePolicyManager d = dpm(c);
        return d != null && d.isDeviceOwnerApp(c.getPackageName());
    }

    private static boolean simpleSaved(Context c) {
        SharedPreferences p = prefs(c);
        return p.getBoolean(K_ENABLED, false) && "simple".equals(p.getString(K_MODE, "full"));
    }

    /** Full kiosk: device owner and PIN set. (A full kiosk whose ownership was removed from outside counts as off.) */
    static boolean fullEnabled(Context c) {
        SharedPreferences p = prefs(c);
        return p.getBoolean(K_ENABLED, false) && !"simple".equals(p.getString(K_MODE, "full")) && isDeviceOwner(c);
    }

    /** Simple kiosk: PIN set, whether or not the app is the device owner. */
    static boolean simpleEnabled(Context c) {
        return simpleSaved(c);
    }

    /** The kiosk is on in either form (locked, or temporarily released). */
    static boolean enabled(Context c) {
        return fullEnabled(c) || simpleEnabled(c);
    }

    /** "full", "simple" or "none". */
    static String mode(Context c) {
        return fullEnabled(c) ? "full" : simpleEnabled(c) ? "simple" : "none";
    }

    private static KioskRelease release(Context c) {
        return new KioskRelease(prefs(c).getLong(K_RELEASED_UNTIL, 0));
    }

    static boolean released(Context c) {
        return enabled(c) && release(c).active(System.currentTimeMillis());
    }

    static long releaseRemainingMs(Context c) {
        return release(c).remainingMs(System.currentTimeMillis());
    }

    static String state(Context c) {
        if (!enabled(c)) return STATE_OFF;
        return release(c).active(System.currentTimeMillis()) ? STATE_RELEASED : STATE_ON;
    }

    // ---- PIN ----

    static long lockRemainingMs(Context c) {
        SharedPreferences p = prefs(c);
        return new PinLockout(p.getInt(K_FAIL, 0), p.getLong(K_LOCKED_UNTIL, 0)).remainingMs(System.currentTimeMillis());
    }

    /** Checks an entered PIN and counts the failure (5 wrong entries lock it for 15 minutes). */
    static synchronized PinCheck checkPin(Context c, String pin) {
        SharedPreferences p = prefs(c);
        long now = System.currentTimeMillis();
        PinLockout l = new PinLockout(p.getInt(K_FAIL, 0), p.getLong(K_LOCKED_UNTIL, 0));
        if (l.isLocked(now)) return new PinCheck(PinLockout.Result.LOCKED, l.remainingMs(now), 0);
        PinLockout.Result r = l.attempt(KioskPin.verify(pin, p.getString(K_PIN, null)), now);
        p.edit().putInt(K_FAIL, l.failures()).putLong(K_LOCKED_UNTIL, l.lockedUntil()).commit();
        return new PinCheck(r, l.remainingMs(now), l.attemptsLeft());
    }

    static void changePin(Context c, String newPin) {
        prefs(c).edit().putString(K_PIN, KioskPin.hash(newPin)).putInt(K_FAIL, 0).putLong(K_LOCKED_UNTIL, 0).commit();
    }

    // ---- switching on ----

    /** Sets the PIN and switches the full kiosk on. Returns null, or a short description of what failed. */
    static String enable(Context c, String pin) {
        if (!isDeviceOwner(c)) return "device owner required";
        prefs(c).edit().putString(K_PIN, KioskPin.hash(pin)).putBoolean(K_ENABLED, true).putString(K_MODE, "full")
                .putInt(K_FAIL, 0).putLong(K_LOCKED_UNTIL, 0).putLong(K_RELEASED_UNTIL, 0)
                .putLong(K_LAST_PIN_REQUEST, 0).commit();
        return apply(c);
    }

    /** Sets the PIN and switches the simple kiosk on (no device ownership needed). */
    static String enableSimple(Context c, String pin) {
        // The first pinning is left to the button on the management screen (the device settings come first):
        // the automatic request waits one period from now.
        prefs(c).edit().putString(K_PIN, KioskPin.hash(pin)).putBoolean(K_ENABLED, true).putString(K_MODE, "simple")
                .putInt(K_FAIL, 0).putLong(K_LOCKED_UNTIL, 0).putLong(K_RELEASED_UNTIL, 0)
                .putLong(K_LAST_PIN_REQUEST, System.currentTimeMillis()).commit();
        return applySimple(c);
    }

    /** A simple kiosk on a device that has since become the device owner: switch to the full kiosk (same PIN). */
    static String upgradeToFull(Context c) {
        if (!isDeviceOwner(c)) return "device owner required";
        prefs(c).edit().putBoolean(K_ENABLED, true).putString(K_MODE, "full").putLong(K_RELEASED_UNTIL, 0).commit();
        return apply(c);
    }

    private static String applySimple(Context c) {
        try {
            // The home screen is declared disabled in the manifest so that a normal install does not show up
            // as a launcher choice; it is switched on only here (no special rights are needed for the own component).
            c.getPackageManager().setComponentEnabledSetting(home(c),
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP);
            return null;
        } catch (RuntimeException e) {
            Log.w(TAG, "home-enable failed", e);
            return "home-enable";
        }
    }

    /**
     * Applies the full kiosk settings (safe to repeat). Each step is tried on its own so that one
     * refusal does not leave the rest undone. Returns null, or the names of the steps that failed.
     */
    static String apply(Context c) {
        if (!isDeviceOwner(c)) return "device owner required";
        DevicePolicyManager d = dpm(c);
        ComponentName a = admin(c);
        KioskPolicy plan = KioskPolicy.forApi(Build.VERSION.SDK_INT);
        StringBuilder failed = new StringBuilder();
        String homeError = applySimple(c);
        if (homeError != null) failed.append(homeError);
        if (plan.lockTask) {
            try {
                d.setLockTaskPackages(a, new String[] {c.getPackageName()});
            } catch (RuntimeException e) {
                fail(failed, "lock-task-packages", e);
            }
        }
        try {
            IntentFilter f = new IntentFilter(Intent.ACTION_MAIN);
            f.addCategory(Intent.CATEGORY_HOME);
            f.addCategory(Intent.CATEGORY_DEFAULT);
            d.addPersistentPreferredActivity(a, f, home(c));
        } catch (RuntimeException e) {
            fail(failed, "home-persistent", e);
        }
        for (String r : KioskPolicy.RESTRICTIONS) {
            try {
                d.addUserRestriction(a, r);
            } catch (RuntimeException e) {
                fail(failed, r, e);
            }
        }
        setBars(c, true, failed);
        return failed.length() == 0 ? null : failed.toString();
    }

    /** Status bar and keyguard switches exist from API 23 only, and only for the device owner. */
    private static void setBars(Context c, boolean disabled, StringBuilder failed) {
        if (!isDeviceOwner(c)) return;
        KioskPolicy plan = KioskPolicy.forApi(Build.VERSION.SDK_INT);
        DevicePolicyManager d = dpm(c);
        ComponentName a = admin(c);
        if (plan.statusBarDisabled) {
            try {
                d.setStatusBarDisabled(a, disabled);
            } catch (RuntimeException e) {
                fail(failed, "status-bar", e);
            }
        }
        if (plan.keyguardDisabled) {
            try {
                d.setKeyguardDisabled(a, disabled);
            } catch (RuntimeException e) {
                fail(failed, "keyguard", e);
            }
        }
    }

    private static void fail(StringBuilder failed, String step, RuntimeException e) {
        Log.w(TAG, step + " failed", e);
        if (failed.length() > 0) failed.append(", ");
        failed.append(step);
    }

    // ---- simple kiosk: what is still to be set on the device ----

    /** The device's "screen pinning" switch (Settings > Security), or null if it cannot be read. */
    static Boolean screenPinningSetting(Context c) {
        try {
            return Settings.System.getInt(c.getContentResolver(), "lock_to_app_enabled") != 0;
        } catch (Settings.SettingNotFoundException | RuntimeException e) {
            return null;
        }
    }

    /** This app is the default home app (what the home button and a restart open). */
    static boolean homeIsThisApp(Context c) {
        try {
            Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo r = c.getPackageManager().resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY);
            return r != null && r.activityInfo != null && c.getPackageName().equals(r.activityInfo.packageName);
        } catch (RuntimeException e) {
            return false;
        }
    }

    static SimpleKiosk.Readiness simpleReadiness(Context c) {
        return SimpleKiosk.readiness(screenPinningSetting(c), homeIsThisApp(c));
    }

    // ---- lock task ----

    @SuppressWarnings("deprecation")
    static boolean pinned(Context c) {
        ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return false;
        if (Build.VERSION.SDK_INT >= 23) return am.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE;
        return am.isInLockTaskMode();
    }

    /**
     * Called by every screen of the app when it comes to the front: enters lock task mode when the kiosk is on.
     * The full kiosk is whitelisted, so this is silent. The simple kiosk makes the system ask the user to
     * confirm, so it only asks now and then (see {@link SimpleKiosk#shouldPrompt}).
     */
    static void enterIfNeeded(Activity a) {
        endReleaseIfExpired(a);
        endUpdateWindowIfDue(a, true);
        if (!enabled(a) || released(a) || !KioskPolicy.forApi(Build.VERSION.SDK_INT).lockTask) return;
        if (pinned(a)) return;
        // A simple kiosk was unpinned so that the installer could open: do not pin again before it is done.
        if (simpleEnabled(a) && updateWindowActive(a)) return;
        if (fullEnabled(a)) {
            startPin(a);
            return;
        }
        long now = System.currentTimeMillis();
        if (SimpleKiosk.shouldPrompt(now, prefs(a).getLong(K_LAST_PIN_REQUEST, 0), false, false)) {
            prefs(a).edit().putLong(K_LAST_PIN_REQUEST, now).commit();
            startPin(a);
        }
    }

    /** Asks for the pinning now (the button of the simple kiosk). */
    static void requestPin(Activity a) {
        if (!enabled(a) || released(a)) return;
        prefs(a).edit().putLong(K_LAST_PIN_REQUEST, System.currentTimeMillis()).commit();
        if (!pinned(a)) startPin(a);
    }

    private static void startPin(Activity a) {
        try {
            a.startLockTask();
        } catch (RuntimeException e) {
            Log.w(TAG, "startLockTask failed", e);
        }
    }

    // ---- temporary release ----

    /** Leaves lock task mode and gives back the status bar and keyguard for {@link KioskRelease#DURATION_MS}. */
    static void startRelease(Activity a) {
        if (!enabled(a)) return;
        KioskRelease r = release(a);
        r.start(System.currentTimeMillis());
        prefs(a).edit().putLong(K_RELEASED_UNTIL, r.until()).commit();
        try {
            a.stopLockTask();
        } catch (RuntimeException e) {
            Log.w(TAG, "stopLockTask failed", e);
        }
        setBars(a, false, new StringBuilder());
    }

    /** Ends a release now (the caller then brings a screen to the front, which locks again). */
    static void endRelease(Context c) {
        // The simple kiosk asks to pin again right away after a release.
        prefs(c).edit().putLong(K_RELEASED_UNTIL, 0).putLong(K_LAST_PIN_REQUEST, 0).commit();
        if (enabled(c)) setBars(c, true, new StringBuilder());
    }

    /** True if a release had run out and was ended just now (the kiosk must be brought back to the front). */
    static boolean endReleaseIfExpired(Context c) {
        if (!enabled(c) || !release(c).expired(System.currentTimeMillis())) return false;
        endRelease(c);
        return true;
    }

    // ---- installing an update from this app ----

    static boolean updateWindowActive(Context c) {
        return KioskUpdateGate.active(System.currentTimeMillis(), prefs(c).getLong(K_UPDATE_UNTIL, 0));
    }

    /**
     * Called just before the system installer is opened for an update. Returns what the caller must do:
     * {@link KioskUpdateGate.Step#UNPIN_FIRST} means "have a screen of this app call {@link #unpinForUpdate}
     * and open the installer a moment later". For the full kiosk everything is done here (allow-list,
     * restriction); it is undone by {@link #endUpdate} (new version started, time out, or the installer was dismissed).
     */
    static KioskUpdateGate.Step beginUpdate(Context c) {
        KioskUpdateGate.Step s = KioskUpdateGate.stepFor(fullEnabled(c), simpleEnabled(c), pinned(c));
        if (s == KioskUpdateGate.Step.NONE) return s;
        long now = System.currentTimeMillis();
        prefs(c).edit().putLong(K_UPDATE_UNTIL, now + KioskUpdateGate.WINDOW_MS).putLong(K_UPDATE_STARTED, now).commit();
        if (s == KioskUpdateGate.Step.WIDEN) widenForUpdate(c);
        return s;
    }

    private static void widenForUpdate(Context c) {
        DevicePolicyManager d = dpm(c);
        ComponentName a = admin(c);
        try {
            java.util.List<String> installers = new java.util.ArrayList<>();
            Intent i = new Intent(Intent.ACTION_VIEW).setDataAndType(
                    android.net.Uri.parse("content://" + c.getPackageName() + ".update/x.apk"),
                    "application/vnd.android.package-archive");
            for (ResolveInfo r : c.getPackageManager().queryIntentActivities(i, 0)) {
                if (r.activityInfo != null) installers.add(r.activityInfo.packageName);
            }
            d.setLockTaskPackages(a, KioskUpdateGate.allowList(c.getPackageName(), installers).toArray(new String[0]));
        } catch (RuntimeException e) {
            Log.w(TAG, "allow-list for the installer failed", e);
        }
        try {
            // "No installs from unknown sources" would block the update itself.
            d.clearUserRestriction(a, "no_install_unknown_sources");
        } catch (RuntimeException e) {
            Log.w(TAG, "lifting the restriction failed", e);
        }
        if (Build.VERSION.SDK_INT < 26) {
            try {
                // Android 7.1 and older: the switch itself must be on. Remember its value to put it back.
                if (!unknownSourcesOn(c)) {
                    d.setSecureSetting(a, Settings.Secure.INSTALL_NON_MARKET_APPS, "1");
                    prefs(c).edit().putString(K_PREV_UNKNOWN_SOURCES, "0").commit();
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "turning on unknown sources failed", e);
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean unknownSourcesOn(Context c) {
        try {
            return Settings.Secure.getInt(c.getContentResolver(), Settings.Secure.INSTALL_NON_MARKET_APPS, 0) == 1
                    || Settings.Global.getInt(c.getContentResolver(), Settings.Global.INSTALL_NON_MARKET_APPS, 0) == 1;
        } catch (RuntimeException e) {
            return true; // cannot tell: do not touch it
        }
    }

    /** A simple kiosk: leave the pinning so that another app (the installer) can open. */
    static void unpinForUpdate(Activity a) {
        try {
            a.stopLockTask();
        } catch (RuntimeException e) {
            Log.w(TAG, "stopLockTask failed", e);
        }
    }

    /** Closes the kiosk again after an update (no-op when no window is open). */
    static void endUpdate(Context c) {
        SharedPreferences p = prefs(c);
        boolean open = p.getLong(K_UPDATE_UNTIL, 0) != 0;
        String prev = p.getString(K_PREV_UNKNOWN_SOURCES, null);
        p.edit().remove(K_UPDATE_UNTIL).remove(K_UPDATE_STARTED).remove(K_PREV_UNKNOWN_SOURCES)
                .putLong(K_LAST_PIN_REQUEST, 0).commit();
        if (!open) return;
        if (prev != null && isDeviceOwner(c)) {
            try {
                dpm(c).setSecureSetting(admin(c), Settings.Secure.INSTALL_NON_MARKET_APPS, prev);
            } catch (RuntimeException e) {
                Log.w(TAG, "restoring unknown sources failed", e);
            }
        }
        // The full kiosk: allow-list back to this app only, restriction back on (the same call as at setup).
        if (fullEnabled(c)) apply(c);
    }

    /**
     * Ends the update window when it ran out, or (a screen of this app is in front) the installer was dismissed.
     * @return true if a window was ended
     */
    static boolean endUpdateWindowIfDue(Context c, boolean screenInFront) {
        SharedPreferences p = prefs(c);
        long until = p.getLong(K_UPDATE_UNTIL, 0);
        if (until == 0) return false;
        long now = System.currentTimeMillis();
        if (KioskUpdateGate.expired(now, until)
                || (screenInFront && KioskUpdateGate.endEarly(now, p.getLong(K_UPDATE_STARTED, 0), until))) {
            endUpdate(c);
            return true;
        }
        return false;
    }

    // ---- switching off ----

    /**
     * Removes every kiosk setting and leaves lock task mode. The full kiosk also gives up device ownership.
     * Returns null, or a short description of what failed (ownership is then still held and the kiosk can be set up again).
     */
    static String disableCompletely(Activity a) {
        if (simpleEnabled(a)) return disableSimple(a);
        if (!isDeviceOwner(a)) return null;
        DevicePolicyManager d = dpm(a);
        ComponentName c = admin(a);
        StringBuilder failed = new StringBuilder();
        try {
            d.clearPackagePersistentPreferredActivities(c, a.getPackageName());
        } catch (RuntimeException e) {
            fail(failed, "home-persistent", e);
        }
        for (String r : KioskPolicy.RESTRICTIONS) {
            try {
                d.clearUserRestriction(c, r);
            } catch (RuntimeException e) {
                fail(failed, r, e);
            }
        }
        setBars(a, false, failed);
        prefs(a).edit().clear().commit();
        try {
            a.stopLockTask();
        } catch (RuntimeException e) {
            Log.w(TAG, "stopLockTask failed", e);
        }
        try {
            d.setLockTaskPackages(c, new String[0]);
        } catch (RuntimeException e) {
            fail(failed, "lock-task-packages", e);
        }
        try {
            a.getPackageManager().setComponentEnabledSetting(home(a),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
        } catch (RuntimeException e) {
            fail(failed, "home-disable", e);
        }
        try {
            d.clearDeviceOwnerApp(a.getPackageName());
        } catch (RuntimeException e) {
            fail(failed, "clear-device-owner", e);
        }
        return failed.length() == 0 ? null : failed.toString();
    }

    @SuppressWarnings("deprecation")
    private static String disableSimple(Activity a) {
        StringBuilder failed = new StringBuilder();
        prefs(a).edit().clear().commit();
        try {
            a.stopLockTask();
        } catch (RuntimeException e) {
            Log.w(TAG, "stopLockTask failed", e);
        }
        try {
            // Forget "always use this app as home" if the user chose it; then switch the home screen off, which
            // also removes it from the launcher choices.
            a.getPackageManager().clearPackagePreferredActivities(a.getPackageName());
        } catch (RuntimeException e) {
            Log.w(TAG, "clear preferred failed", e);
        }
        try {
            a.getPackageManager().setComponentEnabledSetting(home(a),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
        } catch (RuntimeException e) {
            fail(failed, "home-disable", e);
        }
        return failed.length() == 0 ? null : failed.toString();
    }

    // ---- lifecycle ----

    /** At boot: a release never outlives a restart; the full kiosk settings are applied again. */
    static void onBoot(Context c) {
        sync(c);
        endUpdate(c); // an update window never outlives a restart
        if (!enabled(c)) return;
        prefs(c).edit().putLong(K_RELEASED_UNTIL, 0).putLong(K_LAST_PIN_REQUEST, 0).commit();
        if (fullEnabled(c)) apply(c);
        else applySimple(c);
    }

    /**
     * If ownership was removed from outside (adb, a reset of the policy), the full kiosk is gone: put the
     * app back to its normal, kiosk-less state. A simple kiosk does not depend on ownership and stays.
     */
    static void sync(Context c) {
        if (isDeviceOwner(c) || simpleSaved(c)) return;
        try {
            PackageManager pm = c.getPackageManager();
            if (pm.getComponentEnabledSetting(home(c)) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                pm.setComponentEnabledSetting(home(c), PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "home-disable failed", e);
        }
        if (prefs(c).getBoolean(K_ENABLED, false)) prefs(c).edit().clear().commit();
    }
}
