package com.z4motioncam;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.util.Log;

/**
 * Lets the panel and its backlight really go off (setting "screen_off"). Dimming cannot: the lowest
 * brightness a device allows still lights the panel. The device's own screen timeout does it: "stay
 * awake while charging" off (device owner from Android 6), the timeout set to 30 s, and the app drops its
 * keep-screen-on request while dark. lockNow() is not used: its policy would need the device owner to
 * be registered again. The previous values are put back when the setting is switched off.
 */
final class ScreenOff {
    private static final String TAG = "ScreenOff";
    private static final String PREFS = "screenoff";
    static final int TIMEOUT_MS = 30_000;

    private ScreenOff() {}

    static boolean wanted(Context c) {
        return AppSettings.load(c).screenOff && Kiosk.isDeviceOwner(c);
    }

    /** Brings the device settings in line with the app setting (safe to repeat). */
    static void sync(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        boolean want = wanted(c);
        boolean applied = p.getBoolean("applied", false);
        if (!want && !applied) return;
        ContentResolver cr = c.getContentResolver();
        if (want && !applied) {
            p.edit().putBoolean("applied", true)
                    .putInt("stay_on", Settings.Global.getInt(cr, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, 0))
                    .putInt("timeout", Settings.System.getInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, 60_000))
                    .commit();
        }
        int stayOn = want ? 0 : p.getInt("stay_on", 0);
        int timeout = want ? TIMEOUT_MS : p.getInt("timeout", 60_000);
        // Android 5 refuses this one to a device owner: there it is switched off once with adb (README).
        if (android.os.Build.VERSION.SDK_INT >= 23 && Kiosk.isDeviceOwner(c) && Settings.Global.getInt(cr, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, 0) != stayOn) {
            try {
                DevicePolicyManager d = (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
                d.setGlobalSetting(new ComponentName(c, AdminReceiver.class),
                        Settings.Global.STAY_ON_WHILE_PLUGGED_IN, String.valueOf(stayOn));
            } catch (RuntimeException e) {
                Log.w(TAG, "cannot change stay awake while charging", e);
            }
        }
        try {
            if (Settings.System.getInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, 60_000) != timeout) {
                Settings.System.putInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, timeout);
            }
        } catch (RuntimeException e) {
            // Android 6+ needs a separate permission: the device's own timeout then applies
            Log.w(TAG, "cannot change the screen timeout", e);
        }
        if (!want) p.edit().putBoolean("applied", false).commit();
    }
}
