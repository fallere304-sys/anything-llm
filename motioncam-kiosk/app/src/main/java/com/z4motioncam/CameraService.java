package com.z4motioncam;

import android.app.AlarmManager;
import android.app.admin.DevicePolicyManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Binder;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.preference.PreferenceManager;
import android.provider.Settings;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLSocketFactory;

/**
 * Foreground service that owns the camera pipeline and the web server, so monitoring continues
 * even when the activity is not in front. Also watches the battery temperature and throttles or
 * pauses the camera before the phone overheats.
 */
public class CameraService extends Service implements HttpServer.Backend {
    static final String ACTION_RELOAD = "com.z4motioncam.RELOAD";
    /** A person started the app: as {@link #ACTION_RELOAD}, and monitoring goes on. */
    static final String ACTION_APP_START = "com.z4motioncam.APP_START";
    private static final String TAG = "CameraService";
    private static final int NOTIFICATION_ID = 1;

    final class LocalBinder extends Binder {
        CameraService service() {
            return CameraService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final FrameHub hub = new FrameHub();
    private volatile AppSettings settings;
    private volatile RecordingStore store;
    private volatile CameraPipeline pipeline;
    private volatile RemoteAccess remote;
    /** The viewer pages and their API (modes viewer and both), on the same HTTP / HTTPS servers. */
    private volatile ViewerHandler viewer;
    private SSLSocketFactory ddnsTls;
    private HttpServer http;
    private String httpError;
    private byte[] indexHtml;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private PowerManager power;
    /** Turns the screen on (dim) for a moment when the app is brought back after the screen went off. */
    private PowerManager.WakeLock screenOn;
    private final KeepFront keepFront = new KeepFront();
    private boolean wasVisible = true;
    private final DrainWatch drainWatch = new DrainWatch();
    private final Alerts alerts = new Alerts();
    private static final String PREF_TIME = "server_time";
    private boolean timeSyncing;
    private int timeFailures;
    /** Asks the time server; the answer (or the failure) decides when to ask next. Main thread. */
    private final Runnable timeSync = new Runnable() {
        @Override
        public void run() {
            main.removeCallbacks(this);
            if (timeSyncing || destroyed) return;
            timeSyncing = true;
            new Thread("time-sync") {
                @Override
                public void run() {
                    final boolean ok = syncTime();
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            timeSyncing = false;
                            timeFailures = ok ? 0 : timeFailures + 1;
                            if (!destroyed) main.postDelayed(timeSync, ServerClock.nextSyncDelayMs(timeFailures));
                        }
                    });
                }
            }.start();
        }
    };

    /** Learns the server's time and keeps it for the next start. */
    private boolean syncTime() {
        boolean first = ServerClock.APP.syncedAtMs() == 0;
        long before = ServerClock.APP.now() - SystemClock.elapsedRealtime();
        if (!ServerClock.APP.sync(ServerClock.SERVERS, 123, 5_000)) return false;
        long correction = ServerClock.APP.now() - SystemClock.elapsedRealtime() - before;
        saveTime();
        UptimeLog u = uptime;
        if (u == null) return true;
        if (first) {
            u.event("サーバー時刻に合わせました（端末の時計との差 "
                    + (ServerClock.APP.now() - System.currentTimeMillis()) / 1000 + " 秒）");
        }
        if (Math.abs(correction) >= 2_000L) u.event("録画に付ける時刻を " + correction / 1000 + " 秒修正しました");
        return true;
    }

    private void saveTime() {
        String s = ServerClock.APP.save();
        if (s != null) PreferenceManager.getDefaultSharedPreferences(this).edit().putString(PREF_TIME, s).apply();
    }

    /** Changes with every start of the phone ("" when the system does not tell). */
    private static String bootId() {
        try {
            BufferedReader r = new BufferedReader(new FileReader("/proc/sys/kernel/random/boot_id"));
            try {
                String id = r.readLine();
                return id == null ? "" : id.trim();
            } finally {
                r.close();
            }
        } catch (IOException e) {
            return "";
        }
    }
    private final Runnable menuWatch = new Runnable() {
        @Override
        public void run() {
            uptime.keepAlive(snapshot());
            if (uptime.watching()) main.postDelayed(this, UptimeLog.MENU_STEP_MS);
        }
    };

    /** Keeps the records coming for a while, so that a much later power cut is not mistaken. */
    private void watchAfterTrace() {
        // A sleeping CPU (viewer-only mode) would pause them.
        power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Z4MotionCam:trace")
                .acquire(UptimeLog.MENU_WATCH_MS + 2 * UptimeLog.MENU_STEP_MS);
        main.removeCallbacks(menuWatch);
        main.postDelayed(menuWatch, UptimeLog.MENU_STEP_MS);
    }

    /** When this service last turned the screen on, and when the power was last connected or removed. */
    private long wokeScreenAtMs = -OWN_WAKE_MS;
    private long powerChangedAtMs = -POWER_WAKE_MS;
    private static final long OWN_WAKE_MS = 15_000L;
    private static final long POWER_WAKE_MS = 10_000L;

    /** A long press on a dark screen only lights it: the one trace such a forced power off leaves. */
    private final BroadcastReceiver screenOnReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            long now = SystemClock.elapsedRealtime();
            // A starting app lights the screen itself (MainActivity).
            if (uptime == null || now - createdAtMs < OWN_WAKE_MS || now - wokeScreenAtMs < OWN_WAKE_MS
                    || now - powerChangedAtMs < POWER_WAKE_MS) return;
            uptime.screenCameOn(snapshot());
            watchAfterTrace();
        }
    };

    private void wakeScreen() {
        wokeScreenAtMs = SystemClock.elapsedRealtime();
        screenOn.acquire(10_000L);
    }

    /** A system property, "" when it cannot be read (there is no public call for it). */
    private static String systemProperty(String name) {
        try {
            return (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class)
                    .invoke(null, name);
        } catch (Exception e) {
            return "";
        }
    }

    private final BroadcastReceiver menuReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!"globalactions".equals(intent.getStringExtra("reason")) || uptime == null) return;
            uptime.powerMenuOpened(snapshot()); // first: if the button stays held, seconds are left
            watchAfterTrace();
            uptime.event("電源メニューが開かれました（電源ボタンの長押し）");
        }
    };

    private int versionCode() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return 0; // our own package: cannot happen
        }
    }

    private String kioskSeen;
    private static final long FRONT_CHECK_MS = 5_000L;

    private volatile ThermalPolicy.Level thermal = ThermalPolicy.Level.NORMAL;
    private volatile float batteryTempC = Float.NaN;
    private volatile int batteryPct = -1;
    private volatile boolean charging;
    private volatile int batteryVoltageMv = -1;
    private volatile String powerState = "";
    private volatile String batteryHealth = "";
    private volatile UptimeLog uptime;
    /**
     * Monitoring on/off, switchable from the phone or a browser. Off lasts until the app is started
     * again (by a person, at power on or by itself): it is deliberately not kept. Off stops
     * only the camera (no detection, recording or live view); the web servers, locks and the dark
     * screen stay, so it can be switched back on at any time.
     */
    private volatile boolean monitoring = true;
    private static final String PREF_MONITORING = "monitoring";
    /** When a start last cancelled a manual off (server time), 0 once the switch was used again. */
    private static final String PREF_OFF_CANCELLED = "off_cancelled_at";
    private volatile long offCancelledAt;
    private SettingsApi settingsApi;
    /** Decides whether the camera may run (user switch, heat, battery, sleep time, update); see MonitorPolicy. */
    private MonitorPolicy policy;
    private volatile MonitorPolicy.Decision decision;
    private String savedPolicyState = "";
    static final String PREF_POLICY = "policy_state";
    /** While the installer screen is up the camera is stopped (a recording in progress is closed properly). */
    private long updatingUntilMs;
    private static final long UPDATE_HOLD_MS = 3 * 60_000L;
    private static final long POLICY_TICK_MS = 15_000L;
    private final ClockWatch clockWatch = new ClockWatch();
    private UpdateManager updates;
    private final Handler main = new Handler(Looper.getMainLooper());

    private final CameraPipeline.Events pipelineEvents = new CameraPipeline.Events() {
        @Override
        public void event(String text) {
            UptimeLog u = uptime;
            if (u != null) u.event(text);
        }
    };

    /**
     * Watches whether the app's screen is showing. Monitoring itself runs in this service, but some
     * phones and tablets stop the camera or the app once it is hidden or the screen sleeps, so the
     * app is brought back to the front with the screen on (dark) by default.
     */
    private final Runnable frontCheck = new Runnable() {
        @Override
        public void run() {
            main.postDelayed(this, FRONT_CHECK_MS);
            boolean interactive = power.isInteractive();
            ScreenOff.sync(CameraService.this); // follows the setting (changed here or from a browser)
            confirmNotifySetup();
            if (Kiosk.endUpdateWindowIfDue(CameraService.this, false)) {
                // The room made for the installer ran out (the update was not installed): close the kiosk again.
                uptime.event("更新の導入の待ち時間が終わったので、キオスクを閉じました");
                keepFront.reset();
            }
            boolean kiosk = Kiosk.enabled(CameraService.this);
            if (kiosk && Kiosk.endReleaseIfExpired(CameraService.this)) {
                // The temporary release ran out while a settings screen may be open: back to the locked screen.
                uptime.event("キオスクの一時解除が終わりました。キオスクに戻します");
                keepFront.reset();
                bringToFront(interactive);
                kioskSeen = Kiosk.state(CameraService.this);
                return;
            }
            String ks = Kiosk.state(CameraService.this);
            if (kioskSeen != null && !ks.equals(kioskSeen)) {
                uptime.event("キオスクの状態が変わりました: " + kioskLabel(ks));
            }
            kioskSeen = ks;
            boolean visible = AppUi.visible();
            if (wasVisible && !visible) {
                uptime.event(interactive ? "アプリが背面に回りました（ほかのアプリやホーム画面が前面に）" : "画面が消えました");
            }
            wasVisible = visible;
            // Viewer-only mode lets the screen sleep: nothing needs to stay in front.
            if (!settings.keepFront || !settings.cameraEnabled()) return;
            if (!interactive && ScreenOff.wanted(CameraService.this)) {
                keepFront.reset(); // switched off on purpose: do not wake it
                return;
            }
            // Pinned kiosk: other apps cannot cover the app, so only a sleeping screen needs a reaction.
            // Kiosk on but not pinned (a simple kiosk left by the system gesture): the normal check applies.
            // Temporarily released: leave everything alone until the release ends (settings may be open).
            // (While an update is being installed the installer must stay in front, so that counts as released.)
            KioskPolicy.KeepFrontMode mode = KioskPolicy.keepFrontMode(kiosk,
                    Kiosk.STATE_RELEASED.equals(ks) || Kiosk.updateWindowActive(CameraService.this),
                    kiosk && Kiosk.pinned(CameraService.this));
            if (mode == KioskPolicy.KeepFrontMode.SUSPENDED
                    || (mode == KioskPolicy.KeepFrontMode.SCREEN_OFF_ONLY && interactive)) {
                keepFront.reset();
                return;
            }
            switch (keepFront.check(SystemClock.elapsedRealtime(), visible, interactive)) {
                case RELAUNCH:
                    bringToFront(interactive);
                    break;
                case PAUSE:
                    uptime.event("前面に戻してもすぐに閉じられるため、自動で戻すのを" + KeepFront.PAUSE_MS / 60_000
                            + "分休みます（端末の利用時間制限・省電力設定などを確認）");
                    break;
                default:
                    break;
            }
        }
    };

    private static String kioskLabel(String state) {
        return Kiosk.STATE_ON.equals(state) ? "有効" : Kiosk.STATE_RELEASED.equals(state) ? "一時解除中" : "無効";
    }

    @SuppressWarnings("deprecation") // SCREEN_DIM_WAKE_LOCK: the only way for a service to wake the screen.
    private void bringToFront(boolean interactive) {
        if (!interactive) wakeScreen();
        try {
            startActivity(new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(MainActivity.EXTRA_START_DARK, true));
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot bring the app to the front", e);
        }
        uptime.event((interactive ? "アプリを前面に戻しました" : "画面を点けてアプリを前面に戻しました（画面は暗いまま）")
                + (overlayPermissionMissing() ? "。Android 10 以降は「他のアプリの上に重ねて表示」の許可がないと戻せません" : ""));
    }

    /** Android 10+ only lets a background app open its screen with the "display over other apps" permission. */
    boolean overlayPermissionMissing() {
        return Build.VERSION.SDK_INT >= 29 && !Settings.canDrawOverlays(this);
    }

    /** Re-evaluates the policy regularly: the sleep window opens and closes with the clock, not with an event. */
    private final Runnable policyTick = new Runnable() {
        @Override
        public void run() {
            main.postDelayed(this, POLICY_TICK_MS);
            restartIfDue();
            long jump = clockWatch.observe(System.currentTimeMillis(), SystemClock.elapsedRealtime());
            if (jump != 0) uptime.event(ClockWatch.describe(jump));
            applyPolicy();
            if (updates != null) updates.tick();
        }
    };

    private final BroadcastReceiver clockReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String a = intent.getAction();
            if (Intent.ACTION_TIMEZONE_CHANGED.equals(a)) {
                uptime.event("タイムゾーンが " + TimeZone.getDefault().getID() + " に変わりました");
            } else {
                long jump = clockWatch.observe(System.currentTimeMillis(), SystemClock.elapsedRealtime());
                if (jump != 0) uptime.event(ClockWatch.describe(jump));
                saveTime(); // the difference to the device clock changed with it
            }
            applyPolicy();
        }
    };

    private final UpdateManager.Host updateHost = new UpdateManager.Host() {
        @Override
        public void event(String text) {
            UptimeLog u = uptime;
            if (u != null) u.event(text);
        }

        @Override
        public String prepareInstall() {
            // The installer must be allowed to open and "unknown sources" must not be refused.
            if (Kiosk.beginUpdate(CameraService.this) != KioskUpdateGate.Step.NEEDS_RELEASE) return null;
            String why = getString(R.string.kiosk_update_needs_release);
            uptime.event(why);
            return why;
        }

        @Override
        public void launchInstaller(final Intent intent) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    KioskUpdateGate.Step step = Kiosk.beginUpdate(CameraService.this);
                    if (step == KioskUpdateGate.Step.NEEDS_RELEASE) {
                        // The release ran out while the file was being checked.
                        uptime.event(getString(R.string.kiosk_update_needs_release));
                        return;
                    }
                    if (step == KioskUpdateGate.Step.WIDEN) {
                        uptime.event("キオスクを、更新の導入の間だけ開けます（最長 15 分）");
                    }
                    updatingUntilMs = SystemClock.elapsedRealtime() + UPDATE_HOLD_MS;
                    applyPolicy(); // stops the camera and closes the recording before the installer takes over
                    if (!power.isInteractive()) wakeScreen();
                    try {
                        startActivity(intent);
                    } catch (RuntimeException e) {
                        Log.w(TAG, "cannot open the installer", e);
                        uptime.event("導入画面を開けませんでした: " + e.getClass().getSimpleName());
                        updatingUntilMs = 0;
                        applyPolicy();
                    }
                }
            });
        }

        @Override
        public boolean canInstallSilently() {
            return SilentInstall.supported(Build.VERSION.SDK_INT, Kiosk.isDeviceOwner(CameraService.this));
        }

        @Override
        public void installSilently(final File apk, final String versionName) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    uptime.event("更新 " + versionName + " を、確認画面なしで導入します");
                    updatingUntilMs = SystemClock.elapsedRealtime() + UPDATE_HOLD_MS;
                    applyPolicy(); // stops the camera and closes the recording before the app is replaced
                    main.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            new Thread("silent-install") {
                                @Override
                                public void run() {
                                    try {
                                        SilentInstall.install(CameraService.this, apk);
                                    } catch (IOException | RuntimeException e) {
                                        Log.w(TAG, "silent install failed", e);
                                        installFailed("更新の導入を始められませんでした: " + e.getClass().getSimpleName());
                                    }
                                }
                            }.start();
                        }
                    }, 3_000L);
                }
            });
        }

        @Override
        public boolean tooWarm() {
            return thermal.ordinal() >= ThermalPolicy.Level.HOT.ordinal();
        }
    };

    /** The update did not go in: say why and let monitoring resume at once. */
    private void installFailed(final String why) {
        main.post(new Runnable() {
            @Override
            public void run() {
                uptime.event(why);
                updatingUntilMs = 0;
                applyPolicy();
            }
        });
    }

    private final BroadcastReceiver installReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String why = SilentInstall.failureText(
                    intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE),
                    intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
            if (why != null) installFailed(why);
        }
    };

    private int stopMailTick;
    private static final String PREF_STOP_SUBJECT = "stop_mail_subject";
    private static final String PREF_STOP_TEXT = "stop_mail_text";
    private static final String PREF_STOP_QUEUED = "stop_mail_queued";
    /** End time of the session already considered for a mail. */
    private static final String PREF_STOP_SEEN = "stop_mail_seen";
    private static final long STOP_MAIL_GIVE_UP_MS = 24 * 3600_000L;

    /** A stop worth telling about is kept until the mail has gone, over restarts too. */
    private void queueStopMail() {
        SharedPreferences p = PreferenceManager.getDefaultSharedPreferences(this);
        UptimeLog.Stop s = uptime.previousStop();
        if (s == null || s.endMs == p.getLong(PREF_STOP_SEEN, 0)) return;
        SharedPreferences.Editor e = p.edit().putLong(PREF_STOP_SEEN, s.endMs);
        if (EndReason.needsMail(s.reason, s.offMinutes) && mailConfigured(p)) {
            e.putString(PREF_STOP_SUBJECT, EndReason.WHO_YES.equals(EndReason.who(s.reason))
                            ? "人が端末を操作して電源を切った可能性があります" : "見守りが止まっていました")
                    .putString(PREF_STOP_TEXT, s.text(ServerClock.format("M/d HH:mm", s.endMs))
                            + "\nアプリはいま再び起動しています。")
                    .putLong(PREF_STOP_QUEUED, ServerClock.APP.now());
        }
        e.apply();
    }

    private void sendStopMail() {
        final SharedPreferences p = PreferenceManager.getDefaultSharedPreferences(this);
        String text = p.getString(PREF_STOP_TEXT, "");
        if (text.isEmpty() || !mailConfigured(p)) return;
        if (ServerClock.APP.now() - p.getLong(PREF_STOP_QUEUED, 0) > STOP_MAIL_GIVE_UP_MS) {
            p.edit().remove(PREF_STOP_TEXT).apply();
            uptime.event("停止を知らせる警告メールは、24時間送れなかったのでやめました");
            return;
        }
        // Retried every few minutes: only the first failure goes into the journal.
        mail(p.getString(PREF_STOP_SUBJECT, ""), text, stopMailTick <= 1, new Runnable() {
            @Override
            public void run() {
                p.edit().remove(PREF_STOP_TEXT).apply();
            }
        });
    }

    private final Runnable heartbeat = new Runnable() {
        @Override
        public void run() {
            uptime.beat(snapshot());
            saveTime();
            String drain = drainWatch.observe(SystemClock.elapsedRealtime(), batteryPct, charging);
            if (drain != null) {
                uptime.event(drain);
                alert("drain", "充電中なのに電池が減っています", drain);
            }
            String low = alerts.lowBattery(batteryPct);
            if (low != null) alert("low", "電池が少なくなっています", low);
            // A minute after the start (the network is often not up before), then every 5 minutes.
            if (stopMailTick++ % 5 == 0) sendStopMail();
            main.postDelayed(this, UptimeLog.BEAT_MS);
        }
    };

    private final BroadcastReceiver shutdownReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            // The OS announces a normal shutdown / reboot (also its low-battery and overheat ones).
            UptimeLog.Snapshot now = snapshot();
            // The system sets this before the notice: "0..." power off, "1..." restart.
            uptime.end(EndReason.onShutdownNotice(now, uptime.menuAgoMs(),
                    systemProperty("sys.shutdown.requested")), now);
            saveTime();
        }
    };

    private final BroadcastReceiver networkReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            // The global IP may have changed after a reconnect: re-check mapping and DDNS.
            RemoteAccess r = remote;
            if (r != null) r.refreshSoon();
            if (!ServerClock.APP.synced()) main.post(timeSync);
        }
    };

    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            onBattery(intent);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        startForeground(NOTIFICATION_ID, buildNotification());
        scheduleHeartbeat();
        Kiosk.sync(this); // drops a stale kiosk home screen if device ownership was removed from outside

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        power = pm;
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Z4MotionCam:camera");
        wakeLock.setReferenceCounted(false);
        // The CPU wake lock is the camera's: viewer-only mode holds none (see updateWakeLock).
        updateWakeLock(AppSettings.load(this));
        //noinspection deprecation
        screenOn = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP
                | PowerManager.ON_AFTER_RELEASE, "Z4MotionCam:screen");
        screenOn.setReferenceCounted(false);
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wm != null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL, "Z4MotionCam:wifi");
            wifiLock.acquire();
        }

        try {
            InputStream in = getAssets().open("index.html");
            try {
                indexHtml = HttpServer.readAll(in);
            } finally {
                in.close();
            }
        } catch (IOException e) {
            indexHtml = "<h1>index.html missing</h1>".getBytes();
        }

        // The state the decision depends on must exist before the first settings / battery callback.
        settingsApi = new SettingsApi(this);
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(this);
        // Every start of the service (power on, app opened, crash, daily restart, update) goes to
        // monitoring, the field's initial value. Heat, low battery and sleep time stay in force: they are
        // separate reasons (MonitorPolicy).
        Kiosk.grantCamera(this); // power on: nobody is there to answer a permission question
        // First: nothing may record or journal before the clock is back.
        ServerClock.APP.restore(prefs.getString(PREF_TIME, null), bootId());
        // A cancelled manual off is told (viewer-only mode films nothing, so there is nothing to tell).
        boolean offCancelled = !prefs.getBoolean(PREF_MONITORING, true) && AppSettings.load(this).cameraEnabled();
        offCancelledAt = offCancelled ? ServerClock.APP.now() : prefs.getLong(PREF_OFF_CANCELLED, 0);
        monitoring = true;
        prefs.edit().putBoolean(PREF_MONITORING, true).putLong(PREF_OFF_CANCELLED, offCancelledAt).apply();
        uptime = new UptimeLog(new File(getFilesDir(), "uptime"), new UptimeLog.Clock() {
            @Override
            public long wallMs() {
                return ServerClock.APP.now(); // the journal is compared with recording times
            }

            @Override
            public long sinceBootMs() {
                return SystemClock.elapsedRealtime();
            }

            @Override
            public String bootId() {
                return CameraService.bootId();
            }
        });
        policy = new MonitorPolicy(loadPolicyConfig());
        savedPolicyState = prefs.getString(PREF_POLICY, "");
        policy.restore(savedPolicyState); // low-battery pause and sleep-time state survive a restart
        ddnsTls = loadDdnsTls(); // extra roots: Android 5-7 lack some current CAs (DDNS, update server)
        updates = new UpdateManager(this, updateHost, ddnsTls);
        updates.start();

        // Sticky broadcast: returns the current state now, then delivers every change. Registered
        // first so the very first decision already knows the battery level.
        Intent battery = registerReceiver(batteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery != null) onBattery(battery);
        applySettings(AppSettings.load(this));
        registerReceiver(networkReceiver, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
        IntentFilter clock = new IntentFilter(Intent.ACTION_TIME_CHANGED);
        clock.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        clock.addAction(Intent.ACTION_DATE_CHANGED);
        registerReceiver(clockReceiver, clock);
        clockWatch.observe(System.currentTimeMillis(), SystemClock.elapsedRealtime());

        int version = versionCode();
        // Not stored yet: any session still open was written by an older version.
        int lastVersion = prefs.getInt("uptime_version", -1);
        prefs.edit().putInt("uptime_version", version).apply();
        uptime.begin(snapshot(), version != lastVersion, App.takeCrashed(this));
        queueStopMail();
        // Sent by the system when it shows the power menu (long press of the power button).
        registerReceiver(menuReceiver, new IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS));
        registerReceiver(screenOnReceiver, new IntentFilter(Intent.ACTION_SCREEN_ON));
        if (offCancelled) uptime.event(StartNotice.cancelledText(offCancelledAt));
        if (App.afterDailyRestart(this)) {
            uptime.event("毎日05:00の自動再起動から戻りました（起動まで約"
                    + (SystemClock.elapsedRealtime() - prefs.getLong(App.PREF_DAILY_AT, 0)) / 1000 + "秒）");
            // The restart is not news: a low battery already mailed about is not mailed again for it.
            alerts.restoreLowReported(prefs.getBoolean(PREF_DAILY_LOW_MAILED, false));
        }
        registerReceiver(shutdownReceiver, new IntentFilter(Intent.ACTION_SHUTDOWN));
        registerReceiver(installReceiver, new IntentFilter(SilentInstall.ACTION));
        main.post(timeSync);
        applyPolicy();
        main.postDelayed(heartbeat, UptimeLog.BEAT_MS);
        main.postDelayed(frontCheck, FRONT_CHECK_MS);
        main.postDelayed(policyTick, POLICY_TICK_MS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_RELOAD.equals(action)) {
            reloadSettings();
        } else if (ACTION_APP_START.equals(action)) {
            reloadSettings();
            if (!monitoring) {
                setMonitoring(true);
                if (settings.cameraEnabled()) {
                    // Told like any other start that cancels a manual off.
                    offCancelledAt = ServerClock.APP.now();
                    PreferenceManager.getDefaultSharedPreferences(this).edit()
                            .putLong(PREF_OFF_CANCELLED, offCancelledAt).apply();
                    uptime.event(StartNotice.cancelledText(offCancelledAt));
                }
            }
        } else {
            restartIfDue(); // the 5 minute alarm also gets here when nothing keeps the CPU awake
        }
        return START_STICKY;
    }

    private final long createdAtMs = SystemClock.elapsedRealtime();
    private static final String PREF_RESTART_DAY = "daily_restart_day";
    private static final String PREF_DAILY_LOW_MAILED = "daily_low_mailed";
    /** The app is restarted after this long whatever became of the camera stop or the phone reboot. */
    private static final long RESTART_DEADLINE_MS = 90_000L;
    /** Set once the daily restart began: from then on nothing starts the camera again. */
    private boolean restarting;
    private String restartDay;
    private final AtomicBoolean restartDone = new AtomicBoolean();

    /**
     * The daily restart at 05:00 Japan time: the phone itself where the system lets a device owner do
     * that (Android 7+), otherwise the app's process. See {@link DailyRestart} for when.
     */
    private void restartIfDue() {
        if (uptime == null || destroyed || restarting) return;
        SharedPreferences p = PreferenceManager.getDefaultSharedPreferences(this);
        long now = ServerClock.APP.now();
        long mono = SystemClock.elapsedRealtime();
        if (!DailyRestart.due(now, p.getString(PREF_RESTART_DAY, ""), mono - createdAtMs)) return;
        boolean inUse = (updates != null && updates.busy()) || Kiosk.released(this) || Kiosk.updateWindowActive(this);
        if (DailyRestart.postpone(now, mono < updatingUntilMs, inUse)) return; // asked again at the next tick
        beginRestart(DailyRestart.day(now));
    }

    /** Closes the recording in progress (without blocking the main thread), then {@link #finishRestart}. */
    private void beginRestart(String day) {
        restarting = true;
        restartDay = day;
        // Viewer-only mode holds no wake lock: stay awake until this is through.
        power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Z4MotionCam:restart").acquire(2 * RESTART_DEADLINE_MS);
        // A stuck camera driver or main thread must not leave the device half stopped.
        new Thread("restart-deadline") {
            @Override
            public void run() {
                SystemClock.sleep(RESTART_DEADLINE_MS);
                restartProcess();
            }
        }.start();
        // Written first, so that a crash on the way does not bring the same restart again.
        PreferenceManager.getDefaultSharedPreferences(this).edit().putString(PREF_RESTART_DAY, day)
                .putLong(App.PREF_DAILY_AT, SystemClock.elapsedRealtime())
                .putBoolean(PREF_DAILY_LOW_MAILED, alerts.lowReported()).commit();
        uptime.event("毎日05:00の自動再起動を行います");
        uptime.end(UptimeLog.END_DAILY, snapshot());
        main.removeCallbacks(heartbeat);
        main.removeCallbacks(frontCheck);
        main.removeCallbacks(policyTick);
        main.removeCallbacks(timeSync);
        if (pipeline == null) finishRestart();
        else stopPipeline(); // calls finishRestart() when the file is closed (also if a stop was already running)
    }

    private void finishRestart() {
        saveTime();
        // commit() also writes what apply() still had pending: killing the process would lose it.
        PreferenceManager.getDefaultSharedPreferences(this).edit().putString(PREF_RESTART_DAY, restartDay).commit();
        if (rebootDevice()) return; // the deadline thread restarts the app if the phone does not go down
        // Posted: onStartCommand returns first, so the system does not count a death during a start.
        main.post(new Runnable() {
            @Override
            public void run() {
                restartProcess();
            }
        });
    }

    /** Ends the process; the alarm, START_STICKY and the 5 minute alarm each bring the service back. */
    private void restartProcess() {
        if (!restartDone.compareAndSet(false, true)) return;
        try {
            // A screen that is off stays off: only a lit one gets the status screen opened again.
            App.startAgain(getApplicationContext(), 3_000L, power.isInteractive());
        } finally {
            android.os.Process.killProcess(android.os.Process.myPid());
        }
    }

    private boolean rebootDevice() {
        if (Build.VERSION.SDK_INT < 24 || !Kiosk.isDeviceOwner(this)) return false;
        try {
            // Added in API 24; called this way because the build's SDK is older.
            DevicePolicyManager.class.getMethod("reboot", ComponentName.class)
                    .invoke(getSystemService(DEVICE_POLICY_SERVICE), new ComponentName(this, AdminReceiver.class));
            return true;
        } catch (Exception e) { // refused (for example during a call): restart the app instead
            Log.w(TAG, "reboot refused", e);
            return false;
        }
    }

    /** Applies settings changed on the phone or from a browser (no-op when nothing changed). */
    private void reloadSettings() {
        if (restarting) return; // the fresh start reads them
        AppSettings s = AppSettings.load(this);
        if (!s.equals(settings)) applySettings(s);
        else applyPolicy(); // sleep time / battery levels live outside AppSettings
    }

    private final Runnable reload = new Runnable() {
        @Override
        public void run() {
            reloadSettings();
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(heartbeat);
        main.removeCallbacks(frontCheck);
        main.removeCallbacks(policyTick);
        main.removeCallbacks(timeSync);
        main.removeCallbacks(menuWatch);
        saveTime();
        if (updates != null) updates.shutdown();
        try {
            unregisterReceiver(menuReceiver);
            unregisterReceiver(screenOnReceiver);
            unregisterReceiver(clockReceiver);
        } catch (IllegalArgumentException ignored) {
            // never registered
        }
        if (screenOn != null && screenOn.isHeld()) screenOn.release();
        uptime.end(UptimeLog.END_STOP, snapshot()); // no-op after a shutdown notice
        unregisterReceiver(shutdownReceiver);
        unregisterReceiver(installReceiver);
        unregisterReceiver(batteryReceiver);
        unregisterReceiver(networkReceiver);
        destroyed = true;
        stopPipelineNow();
        if (remote != null) remote.shutdown();
        if (http != null) http.stop();
        if (viewer != null) viewer.close();
        hub.close();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        stopForeground(true);
        super.onDestroy();
    }

    private void applySettings(AppSettings s) {
        AppSettings old = settings;
        settings = s;
        updateWakeLock(s);
        stopPipeline();
        if (remote != null) {
            remote.shutdown();
            remote = null;
        }
        store = new RecordingStore(recordingsDir(s.useSdCard), s.minFreeBytes);
        store.deleteStaleParts();
        store.setThumbMaker(new AndroidThumbMaker());
        store.pruneThumbs();
        if (http == null || old == null || old.port != s.port) {
            if (http != null) http.stop();
            // LAN server: plain HTTP, refuses connections from outside the home network.
            http = new HttpServer(s.port, this, null, true, false);
            try {
                http.start();
                httpError = null;
            } catch (IOException e) {
                Log.e(TAG, "http start failed", e);
                httpError = "ポート " + s.port + " を開けません";
                http = null;
            }
        }
        applyViewer(s);
        applyPolicy(); // starts the camera unless something says it must stay off
        if (s.ddnsConfigured() && ddnsTls == null) ddnsTls = loadDdnsTls();
        remote = new RemoteAccess(this, s, this, ddnsTls);
        remote.setViewer(viewer);
        remote.start();
    }

    /** The CPU wake lock is only for the camera; viewer-only mode lets the CPU sleep between requests. */
    private void updateWakeLock(AppSettings s) {
        if (wakeLock == null) return;
        if (s.cameraEnabled() && !wakeLock.isHeld()) wakeLock.acquire();
        else if (!s.cameraEnabled() && wakeLock.isHeld()) wakeLock.release();
    }

    /** (Re)builds the viewer for the current settings and hands it to the LAN server (the HTTPS one gets it in RemoteAccess). */
    private void applyViewer(AppSettings s) {
        ViewerHandler old = viewer;
        viewer = null;
        if (http != null) http.setViewer(null);
        if (old != null) old.close();
        if (http != null) http.setHosts(s.externalHost, s.ddnsDomain);
        if (!s.viewerEnabled()) return;
        ViewerHandler.Config c = new ViewerHandler.Config();
        c.cams = ViewerCameras.parse(s.viewerCameras, s.port).cams;
        c.cameraTzMinutes = s.viewerTzMin;
        c.pollSec = s.viewerPollSec;
        c.cameraAvailable = s.cameraEnabled();
        c.secret = viewerSecret();
        c.externalHost = s.externalHost;
        c.ddnsDomain = s.ddnsDomain;
        c.remoteEnabled = s.remoteEnabled;
        c.remotePort = s.remotePort;
        ViewerHandler v = new ViewerHandler(this, c, new ViewerHandler.Assets() {
            private final java.util.Map<String, byte[]> cache = new java.util.HashMap<>();

            @Override
            public synchronized byte[] read(String name) throws IOException {
                byte[] b = cache.get(name);
                if (b == null) {
                    InputStream in = getAssets().open("viewer/" + name);
                    try {
                        b = HttpServer.readAll(in);
                    } finally {
                        in.close();
                    }
                    cache.put(name, b);
                }
                return b;
            }
        });
        v.setThermal(thermal);
        viewer = v;
        if (http != null) http.setViewer(v);
    }

    /** Random key that binds the bulk-delete confirmation; made once and kept (never leaves the tablet). */
    private byte[] viewerSecret() {
        SharedPreferences p = PreferenceManager.getDefaultSharedPreferences(this);
        String hex = p.getString("viewer_secret", "");
        byte[] b = PasswordHash.unhex(hex);
        if (b == null || b.length != 32) {
            b = new byte[32];
            new java.security.SecureRandom().nextBytes(b);
            p.edit().putString("viewer_secret", PasswordHash.hex(b)).apply();
        }
        return b;
    }

    /**
     * Every 5 minutes the system starts this service again (a no-op while it runs). If the app was
     * killed, for example after an "app not responding" or a crash, monitoring comes back by itself.
     */
    private void scheduleHeartbeat() {
        try {
            AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
            if (am == null) return;
            long every = 5 * 60_000L;
            am.setInexactRepeating(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + every, every,
                    PendingIntent.getService(this, 9, new Intent(this, CameraService.class), PendingIntent.FLAG_UPDATE_CURRENT));
        } catch (RuntimeException e) {
            Log.w(TAG, "heartbeat not scheduled", e);
        }
    }

    private void startPipeline() {
        if (pipeline != null) return;
        pipeline = new CameraPipeline(this, settings, store, hub, pipelineEvents);
        pipeline.setThermalLevel(thermal);
        pipeline.setBatteryPct(batteryPct);
        pipeline.start();
    }

    /** True while an asynchronous stop is in flight; the old pipeline still owns the camera. */
    private boolean pipelineStopping;
    private boolean destroyed;

    /** Stops the camera without blocking the main thread; applyPolicy() runs again when it is closed. */
    private void stopPipeline() {
        final CameraPipeline p = pipeline;
        if (p == null || pipelineStopping) return;
        pipelineStopping = true;
        p.shutdownAsync(new Runnable() {
            @Override
            public void run() {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (pipeline == p) pipeline = null;
                        pipelineStopping = false;
                        if (restarting) finishRestart();
                        else if (!destroyed) applyPolicy(); // start again if the policy wants it on by now
                    }
                });
            }
        });
    }

    /** Blocking stop for service shutdown only. */
    private void stopPipelineNow() {
        if (pipeline == null) return;
        pipeline.shutdown();
        pipeline = null;
    }

    private void onBattery(Intent i) {
        int t = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
        int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        batteryPct = level < 0 || scale <= 0 || level > scale ? -1 : level * 100 / scale; // -1 = could not be read
        boolean plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
        if (plugged != charging && uptime != null) {
            // Connecting or removing power turns some screens on: not the power button then.
            powerChangedAtMs = SystemClock.elapsedRealtime();
            uptime.forgetScreenOn(snapshot());
        }
        charging = plugged;
        batteryVoltageMv = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1);
        int status = i.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
        if (!charging) powerState = "未接続";
        else if (status == BatteryManager.BATTERY_STATUS_FULL) powerState = "満充電";
        else if (status == BatteryManager.BATTERY_STATUS_CHARGING) powerState = "充電中";
        else powerState = "接続中・充電停止"; // plugged in but the charger stopped (e.g. battery too hot)
        batteryHealth = healthText(i.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN));
        if (t != Integer.MIN_VALUE) {
            batteryTempC = t / 10f;
            ThermalPolicy.Level prev = thermal;
            ThermalPolicy.Level next = ThermalPolicy.next(prev, batteryTempC);
            if (next != prev) {
                thermal = next;
                Log.w(TAG, "thermal " + prev + " -> " + next + " (" + batteryTempC + "C)");
                CameraPipeline p = pipeline;
                if (p != null) p.setThermalLevel(next);
                ViewerHandler vh = viewer;
                if (vh != null) vh.setThermal(next); // the viewer backs off with the camera
            }
        }
        if (pipeline != null) pipeline.setBatteryPct(batteryPct);
        // Heat (CRITICAL: release the camera until it cools), low battery and sleep time are all
        // decided together in applyPolicy.
        applyPolicy();
    }

    private MonitorPolicy.Config loadPolicyConfig() {
        SharedPreferences p = PreferenceManager.getDefaultSharedPreferences(this);
        return MonitorPolicy.Config.parse(p.getString("low_batt_pause", "18"), p.getString("low_batt_resume", "50"),
                p.getBoolean("quiet_enabled", true), p.getString("quiet_start", "03:00"), p.getString("quiet_end", "04:00"),
                p.getString("quiet_keep_pct", "80"));
    }

    /**
     * The one place that starts or stops the camera: asks {@link MonitorPolicy} and acts on its
     * answer, journals every transition and keeps the latches for the next start. Main thread.
     */
    private void applyPolicy() {
        if (policy == null || uptime == null || settings == null) return; // not set up yet
        if (restarting) return; // the camera is being closed for good
        MonitorPolicy.Input in = new MonitorPolicy.Input();
        in.monoMs = SystemClock.elapsedRealtime();
        in.wallMs = ServerClock.APP.now();
        in.zone = ServerClock.JST;
        in.userOn = monitoring;
        in.thermalCritical = thermal == ThermalPolicy.Level.CRITICAL;
        in.updating = in.monoMs < updatingUntilMs;
        in.batteryPct = batteryPct;
        policy.setConfig(loadPolicyConfig());
        MonitorPolicy.Decision d = policy.evaluate(in);
        decision = d;
        for (String e : d.events) {
            uptime.event(e);
            if (e.contains("電池") && e.contains("一時停止しました")) alert("stopped", "監視を一時停止しました", e);
        }
        String state = policy.serialize();
        if (!state.equals(savedPolicyState)) {
            savedPolicyState = state;
            PreferenceManager.getDefaultSharedPreferences(this).edit().putString(PREF_POLICY, state).apply();
        }
        if (d.active() && settings.cameraEnabled()) {
            if (pipeline == null) startPipeline();
        } else {
            stopPipeline(); // closes the recording in progress properly
        }
    }

    private static String healthText(int h) {
        switch (h) {
            case BatteryManager.BATTERY_HEALTH_GOOD: return "良好";
            case BatteryManager.BATTERY_HEALTH_OVERHEAT: return "過熱";
            case BatteryManager.BATTERY_HEALTH_DEAD: return "劣化";
            case BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE: return "過電圧";
            case BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE: return "異常";
            case BatteryManager.BATTERY_HEALTH_COLD: return "低温";
            default: return "不明";
        }
    }

    UptimeLog.Snapshot snapshot() {
        UptimeLog.Snapshot s = new UptimeLog.Snapshot();
        s.batteryPct = batteryPct;
        s.tempC = batteryTempC;
        s.voltageMv = batteryVoltageMv;
        s.power = powerState;
        s.health = batteryHealth;
        s.thermal = thermal.name();
        CameraPipeline p = pipeline;
        s.recording = p != null && p.isRecording();
        return s;
    }

    /** TLS for the DuckDNS update: Android 5-7 lack some current root CAs, so bundled ones are added. */
    private static boolean mailConfigured(SharedPreferences p) {
        return Notifier.validUrl(p.getString("notify_url", "")) && !p.getString("notify_secret", "").isEmpty();
    }

    /** Mails a warning when a destination is set up, at most one of a kind per hour. */
    private void alert(String kind, String subject, String text) {
        if (!mailConfigured(PreferenceManager.getDefaultSharedPreferences(this))
                || !alerts.allow(kind, SystemClock.elapsedRealtime())) return;
        mail(subject, text, true, null);
    }

    /** Never blocks the caller; {@code sent} runs (on the sending thread) only when it worked. */
    private void mail(String subject, String text, final boolean logFailure, final Runnable sent) {
        SharedPreferences p = PreferenceManager.getDefaultSharedPreferences(this);
        final String url = p.getString("notify_url", "");
        final String secret = p.getString("notify_secret", "");
        final String title = Build.MODEL + ": " + subject;
        final String body = text + "\n\n端末: " + Build.MODEL + "\n時刻: "
                + ServerClock.format("M/d HH:mm", ServerClock.APP.now()) + "（日本時間）"
                + "\n電池: " + batteryPct + "% " + powerState;
        if (ddnsTls == null) ddnsTls = loadDdnsTls(); // extra root certificates for Android 5
        final SSLSocketFactory tls = ddnsTls;
        new Thread("notify") {
            @Override
            public void run() {
                try {
                    Notifier.send(url, secret, title, body, tls);
                    if (sent != null) sent.run();
                } catch (IOException | RuntimeException e) {
                    UptimeLog u = uptime;
                    if (u != null && logFailure) u.event("警告メールを送れませんでした（" + e.getClass().getSimpleName() + "）");
                }
            }
        }.start();
    }

    /** One confirmation mail whenever the destination was changed, so a wrong setup shows at once. */
    private void confirmNotifySetup() {
        SharedPreferences p = PreferenceManager.getDefaultSharedPreferences(this);
        String url = p.getString("notify_url", "");
        String secret = p.getString("notify_secret", "");
        String now = String.valueOf((url + "\n" + secret).hashCode());
        if (!Notifier.validUrl(url) || secret.isEmpty() || now.equals(p.getString("notify_confirmed", ""))) return;
        p.edit().putString("notify_confirmed", now).apply();
        alert("setup-" + now, "通知の設定ができました", "このメールが届けば、警告は同じように届きます。");
    }

    private SSLSocketFactory loadDdnsTls() {
        try {
            InputStream in = getAssets().open("cacerts.pem");
            try {
                return NetUtil.clientTls(NetUtil.parsePem(new String(HttpServer.readAll(in), "UTF-8")));
            } finally {
                in.close();
            }
        } catch (Exception e) {
            Log.w(TAG, "extra roots unavailable", e);
            return null;
        }
    }

    /** SD card (on devices with a microSD slot) when present and preferred, else internal storage. */
    private File recordingsDir(boolean preferSd) {
        File[] dirs = getExternalFilesDirs(Environment.DIRECTORY_MOVIES);
        File chosen = null;
        if (preferSd) {
            for (int i = 1; i < dirs.length; i++) {
                if (dirs[i] != null && Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(dirs[i]))) {
                    chosen = dirs[i];
                    break;
                }
            }
        }
        if (chosen == null && dirs.length > 0 && dirs[0] != null) chosen = dirs[0];
        if (chosen == null) chosen = new File(getFilesDir(), "movies");
        return new File(chosen, "recordings");
    }

    private Notification buildNotification() {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(getString(R.string.notif_title))
                .setContentIntent(open)
                .setOngoing(true)
                .setPriority(Notification.PRIORITY_LOW)
                .build();
    }

    // ---- accessors for the activity and the web server ----

    FrameHub frameHub() {
        return hub;
    }

    AppSettings settings() {
        return settings;
    }

    private long offCancelledShown() {
        return StartNotice.shownSince(offCancelledAt, ServerClock.APP.now());
    }

    /** What the screen says once after the app started (it comes up dark). */
    String startToast() {
        MonitorPolicy.Decision d = decision;
        return StartNotice.toast(d == null || d.active() ? null : d.text, offCancelledShown() > 0);
    }

    String url() {
        String ip = NetUtil.localIpv4();
        return "http://" + (ip == null ? "(未接続)" : ip) + ":" + settings.port + "/";
    }

    /** One-screen status for the activity. */
    String statusText() {
        CameraPipeline p = pipeline;
        StringBuilder sb = new StringBuilder();
        sb.append(url()).append('\n');
        if (httpError != null) sb.append(httpError).append('\n');
        if (settings.viewerEnabled()) {
            sb.append("ビューア: ").append(url()).append("viewer/").append(settings.cameraEnabled() ? "（カメラ＋ビューア）" : "（ビューア専用）").append('\n');
        }
        UptimeLog.Stop stop = uptime.lastUnplannedStop();
        if (stop != null) sb.append(stop.text(ServerClock.format("M/d HH:mm", stop.endMs))).append('\n');
        if (!settings.cameraEnabled()) {
            sb.append("ビューア専用モード: 撮影・動体検知は行いません（画面は消灯して構いません）\n");
            RemoteAccess vr = remote;
            String vrl = vr == null ? null : vr.statusLine();
            if (vrl != null) sb.append(vrl).append('\n');
            return sb.toString();
        }
        MonitorPolicy.Decision d = decision;
        if (!monitoring && d != null && d.reasons.size() == 1) {
            sb.append("■ 監視オフ（カメラ停止中。ブラウザまたはこの画面から再開できます。再起動すると自動でオンに戻ります）");
        } else if (d != null && !d.active()) {
            sb.append("■ 監視停止中: ").append(d.text);
        } else if (p == null) {
            sb.append("停止中");
        } else if (!p.isRunning()) {
            sb.append("カメラ準備中");
        } else {
            sb.append(p.isRecording() ? "● 録画中" : "監視中");
            sb.append(String.format(Locale.US, "  動き %.1f%%", p.motionRatio() * 100));
            if (settings.personMode()) sb.append(p.personPresent() ? "  人: あり" : "  人: なし");
        }
        sb.append('\n');
        long cancelled = offCancelledShown();
        if (cancelled > 0) sb.append(StartNotice.cancelledText(cancelled)).append('\n');
        sb.append("検知モード: ").append(settings.personMode()
                ? "人を認識（動きを見て、顔・形・体のモデルで人を判定。厳しさ " + settings.personSens + "）" : "動体検知（動きがあれば録画）");
        if (settings.personMode() && p != null) {
            String bm = bodyModelText(p.bodyModelState());
            if (!bm.isEmpty()) sb.append('\n').append(bm);
        }
        sb.append('\n');
        sb.append(String.format(Locale.US, "電池 %.1f℃ %s %s  負荷制御:%s", batteryTempC,
                batteryPct < 0 ? "" : batteryPct + "%", powerState, thermal));
        sb.append('\n');
        long m = uptime.minutes();
        sb.append(String.format(Locale.US, "稼働 %d時間%02d分（%s から）", m / 60, m % 60,
                ServerClock.format("M/d HH:mm", uptime.startWallMs())));
        long daily = uptime.lastDailyRestartMs();
        if (daily > 0) sb.append("\n前回の毎日の自動再起動: ").append(ServerClock.format("M/d HH:mm", daily));
        sb.append('\n').append(ServerClock.APP.statusLine()).append('\n');
        sb.append(String.format(Locale.US, "空き %.1f GB / 録画 %d 件", store.usableBytes() / 1e9, store.list().size()));
        if (p != null && p.storageFull()) sb.append("\n空き容量不足");
        if (p != null && p.error() != null) sb.append('\n').append(p.error());
        RemoteAccess r = remote;
        String rl = r == null ? null : r.statusLine();
        if (rl != null) sb.append('\n').append(rl);
        String ul = updates == null ? null : updates.statusLine();
        if (ul != null) sb.append('\n').append(ul);
        if (Kiosk.isDeviceOwner(this)) sb.append("\nキオスク: ").append(kioskLabel(Kiosk.state(this)));
        if (settings.keepFront && overlayPermissionMissing()) {
            sb.append("\n自動で前面に戻すには「他のアプリの上に重ねて表示」を許可してください");
        }
        return sb.toString();
    }

    @Override
    public byte[] indexHtml() {
        return indexHtml;
    }

    @Override
    public String statusJson() {
        CameraPipeline p = pipeline;
        String state;
        if (!monitoring) state = "paused";
        else if (p == null) state = thermal == ThermalPolicy.Level.CRITICAL ? "cooling" : "stopped";
        else if (!p.isRunning()) state = "starting";
        else state = p.isRecording() ? "recording" : "watching";
        String err = p == null ? null : p.error();
        String base = String.format(Locale.US,
                "{\"state\":\"%s\",\"motion\":%.4f,\"lastMotion\":%d,\"tempC\":%.1f,\"battery\":%d,\"power\":%s,"
                        + "\"charging\":%b,\"thermal\":\"%s\",\"freeBytes\":%d,\"storageFull\":%b,"
                        + "\"rotation\":%d,\"viewers\":%d,\"error\":%s,\"monitoring\":%b,\"kiosk\":\"%s\",\"remote\":%s}",
                state, p == null ? 0f : p.motionRatio(), p == null ? 0L : p.lastMotionWallMs(),
                Float.isNaN(batteryTempC) ? 0f : batteryTempC, batteryPct, HttpServer.jsonString(powerState), charging, thermal,
                store.usableBytes(), p != null && p.storageFull(), settings.rotation, hub.clients(),
                err == null ? "null" : HttpServer.jsonString(err), monitoring, Kiosk.state(this),
                remote == null ? "null" : remote.statusJson());
        // New items are appended only: gas-viewer and older pages read the ones above.
        return base.substring(0, base.length() - 1) + extraStatusJson(p) + "}";
    }

    /** Status line about the body model (person mode). */
    static String bodyModelText(String state) {
        if ("ok".equals(state)) return "体のモデル: あり（明るいときだけ確認）";
        if ("none".equals(state)) return "体のモデルなし（顔と形だけで判定）";
        if ("failed".equals(state)) return "体のモデル: 使えません（顔と形だけで判定）";
        return "";
    }

    private String extraStatusJson(CameraPipeline p) {
        MonitorPolicy.Decision d = decision;
        MonitorPolicy.Config c = policy.config();
        StringBuilder sb = new StringBuilder();
        sb.append(",\"mode\":\"").append(settings.detectMode).append('"');
        sb.append(",\"person\":{\"bodyModel\":\"").append(p == null ? "" : p.bodyModelState()).append("\",\"present\":").append(p != null && p.personPresent())
                .append(",\"lastSeen\":").append(p == null ? 0L : p.lastPersonWallMs())
                .append(",\"basis\":").append(HttpServer.jsonString(p == null ? "" : p.personBasis())).append('}');
        sb.append(",\"policy\":{\"active\":").append(d == null || d.active())
                .append(",\"primary\":").append(d == null || d.primary == null ? "null" : "\"" + d.primary.key + "\"")
                .append(",\"reasons\":").append(d == null ? "[]" : d.reasonsJson())
                .append(",\"text\":").append(d == null || d.text == null ? "null" : HttpServer.jsonString(d.text))
                .append(",\"lowBattery\":{\"pauseBelow\":").append(c.lowPausePct).append(",\"resumeAt\":").append(c.lowResumePct)
                .append(",\"latched\":").append(policy.lowLatched()).append('}')
                .append(",\"quiet\":{\"enabled\":").append(c.quietEnabled)
                .append(",\"start\":\"").append(QuietHours.format(c.quietStartMin)).append("\",\"end\":\"")
                .append(QuietHours.format(c.quietEndMin)).append("\",\"keepPct\":").append(c.quietKeepPct)
                .append(",\"paused\":").append(policy.quietPaused()).append("}}");
        sb.append(",\"update\":").append(updates == null ? "null" : updates.json());
        sb.append(",\"time\":").append(ServerClock.APP.statusJson());
        // "since" changes with every start of the app: an open page then reconnects its live picture.
        sb.append(",\"since\":").append(uptime.startWallMs()).append(",\"dailyRestart\":").append(uptime.lastDailyRestartMs());
        sb.append(",\"offCancelled\":").append(offCancelledShown());
        UptimeLog.Stop stop = uptime.lastUnplannedStop();
        sb.append(",\"lastStop\":").append(stop == null ? "null" : stop.json());
        return sb.toString();
    }

    @Override
    public boolean monitoring() {
        return monitoring;
    }

    /** Switches monitoring; callable from any thread (the camera is started/stopped on the main thread). */
    @Override
    public void setMonitoring(final boolean on) {
        monitoring = on; // only the user's own switch; heat, battery and sleep time are separate reasons
        offCancelledAt = 0; // somebody has seen to the switch
        PreferenceManager.getDefaultSharedPreferences(this).edit().putBoolean(PREF_MONITORING, on)
                .remove(PREF_OFF_CANCELLED).apply();
        main.post(new Runnable() {
            @Override
            public void run() {
                applyPolicy();
            }
        });
    }

    UpdateManager updates() {
        return updates;
    }

    @Override
    public String updateJson() {
        return updates == null ? "null" : updates.json();
    }

    @Override
    public String updateAction(String action) {
        if (updates == null) return "更新機能を利用できません";
        if ("check".equals(action)) return updates.check(true);
        if ("download".equals(action)) return updates.download();
        if ("install".equals(action)) return updates.install();
        return "不明な操作です";
    }

    @Override
    public UpdatePush.Result acceptUpdate(String code, InputStream body, long length) {
        if (updates == null) return UpdatePush.Result.fail(503, "更新機能を利用できません");
        return updates.acceptPush(code, body, length);
    }

    @Override
    public String settingsJson() {
        return settingsApi.json();
    }

    @Override
    public String updateSettings(java.util.Map<String, String> changes) {
        String error = settingsApi.update(changes);
        if (error == null) {
            // Apply after the HTTP reply has gone out: a port change restarts the server.
            main.removeCallbacks(reload);
            main.postDelayed(reload, 800);
        }
        return error;
    }

    @Override
    public String uptimeJson() {
        return uptime.json();
    }

    @Override
    public RecordingStore store() {
        return store;
    }

    @Override
    public FrameHub frames() {
        return hub;
    }

    @Override
    public String password() {
        return settings.password;
    }
}
