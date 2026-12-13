package com.z4motioncam;

import android.app.AlarmManager;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;

/** Application: if the app crashes, schedules a restart of the monitoring service. */
public class App extends Application {
    private static final String PREFS = "crash";
    private static final String K_LAST = "last_crash_wall";

    @Override
    public void onCreate() {
        super.onCreate();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                try {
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
        startAgain(c, delay);
    }

    /** Has the system start the service (and, without the kiosk, the status screen) again shortly. */
    static void startAgain(Context c, long delay) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        long at = SystemClock.elapsedRealtime() + delay;
        am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, PendingIntent.getService(c, 7,
                new Intent(c, CameraService.class), PendingIntent.FLAG_UPDATE_CURRENT));
        if (!Kiosk.enabled(c)) {
            // The status screen comes back too (the kiosk's own home screen is restarted by Android).
            am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, at + 1_000L, PendingIntent.getActivity(c, 8,
                    new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            .putExtra(MainActivity.EXTRA_START_DARK, true), PendingIntent.FLAG_UPDATE_CURRENT));
        }
    }
}
