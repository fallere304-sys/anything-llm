package com.z4motioncam;

import android.Manifest;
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
 * Kiosk mode (a dedicated device): lock task mode, a fixed home screen and a few user restrictions.
 * It is only active while this app is the device owner AND a PIN was set; otherwise nothing here
 * changes how the app behaves. The state lives in its own preferences file, which no web endpoint
 * can reach (the LAN and remote settings API only touches the keys listed in {@link SettingsSpec}).
 */
final class Kiosk {
    private static final String TAG = "Kiosk";
    private static final String PREFS = "kiosk";
    private static final String K_ENABLED = "enabled";
    private static final String K_PIN = "pin";
    private static final String K_FAIL = "fail";
    private static final String K_LOCKED_UNTIL = "locked_until";
    /** The monitoring switch has its own failure count, so guessing from the network cannot lock the admin screen. */
    private static final String K_RELEASED_UNTIL = "released_until";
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

    /** Device owner and PIN set: the kiosk is on (locked, or temporarily released). */
    static boolean enabled(Context c) {
        return isDeviceOwner(c) && prefs(c).getBoolean(K_ENABLED, false);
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

    // ---- camera permission ----

    /**
     * A device owner may grant itself the camera (Android 6+): an unattended start must not end at a
     * permission question, which nobody answers and which lock task mode would not even show.
     */
    static void grantCamera(Context c) {
        if (Build.VERSION.SDK_INT < 23 || !isDeviceOwner(c)
                || c.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            return;
        }
        setCameraGrant(c, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED);
    }

    private static void setCameraGrant(Context c, int state) {
        try {
            dpm(c).setPermissionGrantState(admin(c), c.getPackageName(), Manifest.permission.CAMERA, state);
        } catch (RuntimeException e) {
            Log.w(TAG, "camera permission", e);
        }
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

    /** Sets the PIN and switches the kiosk on. Returns null, or a short description of what failed. */
    static String enable(Context c, String pin) {
        if (!isDeviceOwner(c)) return "device owner required";
        prefs(c).edit().putString(K_PIN, KioskPin.hash(pin)).putBoolean(K_ENABLED, true)
                .putInt(K_FAIL, 0).putLong(K_LOCKED_UNTIL, 0).putLong(K_RELEASED_UNTIL, 0).commit();
        return apply(c);
    }

    /**
     * Applies the kiosk settings (safe to repeat). Each step is tried on its own so that one
     * refusal does not leave the rest undone. Returns null, or the names of the steps that failed.
     */
    static String apply(Context c) {
        if (!isDeviceOwner(c)) return "device owner required";
        DevicePolicyManager d = dpm(c);
        ComponentName a = admin(c);
        KioskPolicy plan = KioskPolicy.forApi(Build.VERSION.SDK_INT);
        StringBuilder failed = new StringBuilder();
        try {
            // The home screen is declared disabled in the manifest so that a normal install does not
            // show up as a launcher choice; it is switched on only here.
            c.getPackageManager().setComponentEnabledSetting(home(c),
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP);
        } catch (RuntimeException e) {
            fail(failed, "home-enable", e);
        }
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

    /** Status bar and keyguard switches exist from API 23 only (Android 5 relies on lock task mode). */
    private static void setBars(Context c, boolean disabled, StringBuilder failed) {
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

    // ---- lock task ----

    @SuppressWarnings("deprecation")
    static boolean pinned(Context c) {
        ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return false;
        if (Build.VERSION.SDK_INT >= 23) return am.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE;
        return am.isInLockTaskMode();
    }

    /** Called by every screen of the app when it comes to the front: enters lock task mode when the kiosk is on. */
    static void enterIfNeeded(Activity a) {
        endReleaseIfExpired(a);
        endUpdateWindowIfDue(a, true);
        lock(a, 0);
    }

    /**
     * Android 5 refuses a lock request from a screen that is still on its way to the front (seen in
     * onResume when the app returns from a settings screen), so the result is checked and asked again.
     */
    private static final long[] LOCK_RETRY_MS = {300L, 1_000L, 3_000L, 8_000L};

    private static void lock(final Activity a, final int attempt) {
        if (a.isFinishing() || !enabled(a) || released(a) || !KioskPolicy.forApi(Build.VERSION.SDK_INT).lockTask
                || pinned(a)) {
            return;
        }
        try {
            a.startLockTask();
        } catch (RuntimeException e) {
            Log.w(TAG, "startLockTask failed", e);
        }
        if (attempt >= LOCK_RETRY_MS.length) return;
        a.getWindow().getDecorView().postDelayed(new Runnable() {
            @Override
            public void run() {
                lock(a, attempt + 1);
            }
        }, LOCK_RETRY_MS[attempt]);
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
        if (KioskUpdateGate.releaseLiftsInstallRestriction(Build.VERSION.SDK_INT)) {
            try {
                dpm(a).clearUserRestriction(admin(a), "no_install_unknown_sources");
            } catch (RuntimeException e) {
                Log.w(TAG, "lifting the restriction failed", e);
            }
        }
    }

    /** Ends a release now (the caller then brings a screen to the front, which locks again). */
    static void endRelease(Context c) {
        prefs(c).edit().putLong(K_RELEASED_UNTIL, 0).commit();
        if (!enabled(c)) return;
        setBars(c, true, new StringBuilder());
        for (String r : KioskPolicy.RESTRICTIONS) {
            try {
                dpm(c).addUserRestriction(admin(c), r);
            } catch (RuntimeException e) {
                Log.w(TAG, r + " failed", e);
            }
        }
    }

    /** A new version was installed: close whatever was opened for it (update window or release). */
    static void onPackageReplaced(Context c) {
        endUpdate(c);
        if (released(c)) endRelease(c);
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
     * Called just before the system installer is opened for an update (the installer is another app, which
     * lock task mode would refuse). Opens the room for it: allow-list, restriction, "unknown sources" (see
     * {@link KioskUpdateGate}). It is undone by {@link #endUpdate} (new version started, time out, or the
     * installer was dismissed). Does nothing unless the kiosk is on; on Android 5 it opens nothing and
     * answers {@link KioskUpdateGate.Step#NEEDS_RELEASE} while locked.
     */
    static KioskUpdateGate.Step beginUpdate(Context c) {
        KioskUpdateGate.Step s = KioskUpdateGate.stepFor(enabled(c), released(c), Build.VERSION.SDK_INT);
        if (s != KioskUpdateGate.Step.WIDEN) return s;
        long now = System.currentTimeMillis();
        prefs(c).edit().putLong(K_UPDATE_UNTIL, now + KioskUpdateGate.WINDOW_MS).putLong(K_UPDATE_STARTED, now).commit();
        widenForUpdate(c);
        return s;
    }

    private static void widenForUpdate(Context c) {
        DevicePolicyManager d = dpm(c);
        ComponentName a = admin(c);
        try {
            java.util.List<String> installers = new java.util.ArrayList<>();
            Intent i = new Intent(Intent.ACTION_VIEW).setDataAndType(
                    android.net.Uri.parse(KioskUpdateGate.probeUri(Build.VERSION.SDK_INT, c.getPackageName())),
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

    /** Closes the kiosk again after an update (no-op when no window is open). */
    static void endUpdate(Context c) {
        SharedPreferences p = prefs(c);
        boolean open = p.getLong(K_UPDATE_UNTIL, 0) != 0;
        String prev = p.getString(K_PREV_UNKNOWN_SOURCES, null);
        p.edit().remove(K_UPDATE_UNTIL).remove(K_UPDATE_STARTED).remove(K_PREV_UNKNOWN_SOURCES).commit();
        if (!open) return;
        if (prev != null && isDeviceOwner(c)) {
            try {
                dpm(c).setSecureSetting(admin(c), Settings.Secure.INSTALL_NON_MARKET_APPS, prev);
            } catch (RuntimeException e) {
                Log.w(TAG, "restoring unknown sources failed", e);
            }
        }
        // Allow-list back to this app only, restriction back on (the same call as at setup).
        if (enabled(c)) apply(c);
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
     * Removes every kiosk setting, leaves lock task mode and gives up device ownership. Returns null,
     * or a short description of what failed (ownership is then still held and the kiosk can be set up again).
     */
    static String disableCompletely(Activity a) {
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
        // The camera stays allowed, but is the person's to change again.
        if (Build.VERSION.SDK_INT >= 23) setCameraGrant(a, DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT);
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
            // Ownership gone, the app would stay listed as a device administrator (seen on Android 5)
            // and could not be uninstalled: drop that too, so the device is back to normal.
            d.removeActiveAdmin(c);
        } catch (RuntimeException e) {
            fail(failed, "clear-device-owner", e);
        }
        return failed.length() == 0 ? null : failed.toString();
    }

    // ---- lifecycle ----

    /** At boot: a release or an update window never outlives a restart; the kiosk settings are applied again. */
    static void onBoot(Context c) {
        sync(c);
        endUpdate(c);
        if (!enabled(c)) return;
        prefs(c).edit().putLong(K_RELEASED_UNTIL, 0).commit();
        apply(c);
    }

    /**
     * If ownership was removed from outside (adb, a reset of the policy), the home screen must not
     * stay selectable: put the app back to its normal, kiosk-less state.
     */
    static void sync(Context c) {
        if (isDeviceOwner(c)) return;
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
