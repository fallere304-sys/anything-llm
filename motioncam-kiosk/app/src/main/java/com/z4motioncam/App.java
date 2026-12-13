package com.z4motioncam;

import android.app.AlarmManager;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import android.preference.PreferenceManager;

/** Application: if the app crashes, schedules a restart of the monitoring service. */
public class App extends Application {
    private static final String PREFS = "crash";
    private static final String K_LAST = "last_crash_wall";
    private static final String K_CRASHED = "crashed";

    /** Whether the app crashed since this was last asked. */
    static boolean takeCrashed(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        boolean crashed = p.getBoolean(K_CRASHED, false);
        if (crashed) p.edit().remove(K_CRASHED).apply();
        return crashed;
    }
    /** Time since the phone was started at the last daily restart. */
    static final String PREF_DAILY_AT = "daily_restart_elapsed";

    /** True for a short while after the daily restart: nothing may light up the screen by itself. */
    static boolean afterDailyRestart(Context c) {
        return DailyRestart.justRestarted(SystemClock.elapsedRealtime(),
                PreferenceManager.getDefaultSharedPreferences(c).getLong(PREF_DAILY_AT, 0));
    }

    /** Set in {@link #onCreate}, which runs before any screen or service of the app. */
    static AppStart start = new AppStart(0);

    @Override
    public void onCreate() {
        super.onCreate();
        start = new AppStart(SystemClock.elapsedRealtime());
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                try {
                    // Read (and cleared) at the next start: the record then says "crash".
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(K_CRASHED, true).commit();
                    scheduleRestart(App.this);
                } catch (Throwable ignored) {
                    // the original crash handling must run regardless
                }
                if (previous != null) previous.uncaughtException(t, e);
                else System.exit(2);
            }
        });
    }

    /** Restart delay: 3 s, or 60 s when the previous crash was less than a minute ago (no crash loop). */
    static long restartDelayMs(long lastCrashWallMs, long nowWallMs) {
        return lastCrashWallMs > 0 && nowWallMs - lastCrashWallMs < 60_000L ? 60_000L : 3_000L;
    }

    static void scheduleRestart(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        long delay = restartDelayMs(p.getLong(K_LAST, 0), now);
        p.edit().putLong(K_LAST, now).commit();
        startAgain(c, delay, true);
    }

    /**
     * Has the system start the service again shortly, and, with {@code openScreen} and without the kiosk,
     * the status screen (which would turn a sleeping screen on).
     */
    static void startAgain(Context c, long delay, boolean openScreen) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        long at = SystemClock.elapsedRealtime() + delay;
        wakeAt(am, at, PendingIntent.getService(c, 7,
                new Intent(c, CameraService.class), PendingIntent.FLAG_UPDATE_CURRENT));
        if (openScreen && !Kiosk.enabled(c)) {
            // The status screen comes back too (the kiosk's own home screen is restarted by Android).
            wakeAt(am, at + 1_000L, PendingIntent.getActivity(c, 8,
                    new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            .putExtra(MainActivity.EXTRA_START_DARK, true), PendingIntent.FLAG_UPDATE_CURRENT));
        }
    }

    /** Not the plain set(): that one may be put off (batched, or until Android 6 leaves its idle sleep). */
    private static void wakeAt(AlarmManager am, long at, PendingIntent what) {
        if (Build.VERSION.SDK_INT >= 23) am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, what);
        else am.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, what);
    }
}
