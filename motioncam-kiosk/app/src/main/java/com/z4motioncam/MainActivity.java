package com.z4motioncam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Status screen. Shows a low-rate preview and status for 30 s after a touch, then drops the
 * backlight to its minimum over an all-black window and stops all screen updates. Any touch
 * brings it back (the waking touch is swallowed so it cannot press a button by accident).
 */
public class MainActivity extends Activity {
    /** Opened by the service or at boot: start with the screen already dark (a sleeping nursery). */
    static final String EXTRA_START_DARK = "start_dark";
    private static final int REQ_CAMERA = 1;
    /** The overlay-permission explanation is shown once per app start, not at every return. */
    private static boolean overlayAsked;
    private static final long REFRESH_MS = 500L;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private ImageView preview;
    private TextView status;
    private View blackout;
    private CameraService service;
    private boolean dimmed;
    private boolean swallowGesture;
    private boolean resumed;
    private boolean bound;
    private boolean startDark;
    /** The person started the app: the service is told to monitor as soon as it may be started. */
    private boolean appStart;
    private long shownSeq = -1;
    private int tick;
    private Button monitorButton;
    private Button updateButton;
    private View kioskButton;
    /** The kiosk setup is offered once per app start, not at every return to this screen. */
    private static boolean kioskOffered;
    /** "Monitoring began" is said once per app start. */
    private static boolean startTold;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((CameraService.LocalBinder) binder).service();
            refresh.run();
            tellStart();
            maybeAskOverlayPermission();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
        }
    };

    private final Runnable dim = new Runnable() {
        @Override
        public void run() {
            setDimmed(true);
        }
    };

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            ui.removeCallbacks(this);
            if (dimmed || !resumed || service == null) return;
            // The status lists the recordings directory, so refresh it less often than the image.
            if (tick++ % 4 == 0) {
                status.setText(service.statusText());
                updateMonitorButton(); // may have been switched from a browser
                updateUpdateButton();
            }
            if (!service.monitoring() || !service.settings().cameraEnabled()) {
                // Camera is off: show no stale picture.
                preview.setImageDrawable(null);
                shownSeq = -1;
                ui.postDelayed(this, REFRESH_MS);
                return;
            }
            FrameHub hub = service.frameHub();
            hub.request(System.currentTimeMillis());
            FrameHub.Frame f = hub.latest();
            if (f != null && f.seq != shownSeq) {
                shownSeq = f.seq;
                // Live JPEGs are at most 960 px wide (large frames are halved), so decode as is.
                Bitmap b = BitmapFactory.decodeByteArray(f.jpeg, 0, f.jpeg.length);
                if (b != null) preview.setImageBitmap(b);
            }
            preview.setRotation(service.settings().rotation);
            ui.postDelayed(this, REFRESH_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
        // Right after the daily restart nobody is here: come up dark, and do not wake a screen that is off.
        boolean restarted = App.afterDailyRestart(this);
        if (!restarted || ((PowerManager) getSystemService(POWER_SERVICE)).isInteractive()) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        applyScreenPolicy();
        appStart = openedByPerson(getIntent(), savedInstanceState != null);
        startDark = restarted || getIntent().getBooleanExtra(EXTRA_START_DARK, false);
        setContentView(R.layout.activity_main);
        preview = (ImageView) findViewById(R.id.preview);
        status = (TextView) findViewById(R.id.status);
        blackout = findViewById(R.id.blackout);
        findViewById(R.id.btn_settings).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SettingsActivity.class));
            }
        });
        kioskButton = findViewById(R.id.btn_kiosk);
        kioskButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openKiosk();
            }
        });
        monitorButton = (Button) findViewById(R.id.btn_monitor);
        monitorButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (service == null) return;
                final boolean next = !service.monitoring();
                if (!Kiosk.enabled(MainActivity.this)) {
                    service.setMonitoring(next);
                    updateMonitorButton();
                    warnOffIsNotKept(next);
                    return;
                }
                // Kiosk on: switching monitoring needs the kiosk PIN.
                KioskUi.askPin(MainActivity.this, R.string.kiosk_pin_title, new KioskUi.Callback() {
                    @Override
                    public void ok() {
                        if (service != null) service.setMonitoring(next);
                        updateMonitorButton();
                        warnOffIsNotKept(next);
                    }

                    @Override
                    public void cancel() {
                    }
                });
            }
        });
        updateButton = (Button) findViewById(R.id.btn_update);
        updateButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showUpdateDialog();
            }
        });
        Kiosk.grantCamera(this);
        if (!needsCamera() || hasCameraPermission()) {
            startMonitoring();
        } else if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(new String[] {Manifest.permission.CAMERA}, REQ_CAMERA);
        }
    }

    /** Viewer-only mode never films: no camera permission is asked for, and the screen may sleep. */
    private boolean needsCamera() {
        return AppSettings.load(this).cameraEnabled();
    }

    private void applyScreenPolicy() {
        if (needsCamera()) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private boolean hasCameraPermission() {
        return Build.VERSION.SDK_INT < 23
                || checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        if (requestCode != REQ_CAMERA) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            startMonitoring();
        } else {
            Toast.makeText(this, R.string.permission_denied, Toast.LENGTH_LONG).show();
            finish();
        }
    }

    private void startMonitoring() {
        // RELOAD applies settings changed in SettingsActivity; it is a no-op when nothing changed.
        startService(new Intent(this, CameraService.class)
                .setAction(appStart ? CameraService.ACTION_APP_START : CameraService.ACTION_RELOAD));
        appStart = false;
        if (!bound) bound = bindService(new Intent(this, CameraService.class), connection, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        startDark = intent.getBooleanExtra(EXTRA_START_DARK, false);
        Kiosk.enterIfNeeded(this); // brought back after a temporary release
        // The icon tapped while the app was already running.
        if (openedByPerson(intent, false)) {
            appStart = true;
            if (!needsCamera() || hasCameraPermission()) startMonitoring();
        }
    }

    private static boolean openedByPerson(Intent i, boolean restored) {
        return AppStart.openedByPerson(i.getAction(), i.hasCategory(Intent.CATEGORY_LAUNCHER), restored);
    }

    /** Kiosk on: the switch screen (the home of the kiosk). Kiosk not yet set up: its setup. */
    private void openKiosk() {
        startActivity(new Intent(this, Kiosk.enabled(this) ? KioskHomeActivity.class : KioskAdminActivity.class));
    }

    /** Back must not leave the app while the kiosk is on: it goes to the switch screen instead. */
    @Override
    public void onBackPressed() {
        if (Kiosk.enabled(this)) {
            openKiosk();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        AppUi.onStart();
    }

    @Override
    protected void onStop() {
        AppUi.onStop();
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        App.start.monitoringShown(); // the switch screen opened from here must stay
        hideSystemBars();
        boolean owner = Kiosk.isDeviceOwner(this);
        kioskButton.setVisibility(owner ? View.VISIBLE : View.GONE);
        Kiosk.enterIfNeeded(this);
        if (owner && !kioskOffered && !Kiosk.enabled(this) && !App.afterDailyRestart(this)) {
            // This app was made the device owner (adb) but the kiosk is not set up yet: ask for the PIN.
            kioskOffered = true;
            startActivity(new Intent(this, KioskAdminActivity.class));
        }
        applyScreenPolicy();
        if ((hasCameraPermission() || !needsCamera()) && service != null) {
            startService(new Intent(this, CameraService.class).setAction(CameraService.ACTION_RELOAD));
        }
        setDimmed(startDark);
        startDark = false;
    }

    /** The screen comes up black at power on: say that monitoring began (not at the 05:00 restart). */
    private void tellStart() {
        if (startTold || service == null || !App.start.justStarted(SystemClock.elapsedRealtime())) return;
        startTold = true;
        if (App.afterDailyRestart(this) || !service.settings().cameraEnabled()) return;
        Toast.makeText(this, service.startToast(), Toast.LENGTH_LONG).show();
    }

    private void maybeAskOverlayPermission() {
        if (overlayAsked || service == null || !service.settings().keepFront || !service.settings().cameraEnabled() || !service.overlayPermissionMissing()) return;
        overlayAsked = true;
        new AlertDialog.Builder(this)
                .setTitle(R.string.overlay_title)
                .setMessage(R.string.overlay_message)
                .setPositiveButton(R.string.overlay_open, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        try {
                            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:" + getPackageName())));
                        } catch (RuntimeException e) {
                            Toast.makeText(MainActivity.this, R.string.overlay_message, Toast.LENGTH_LONG).show();
                        }
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    @Override
    protected void onPause() {
        resumed = false;
        ui.removeCallbacks(dim);
        ui.removeCallbacks(refresh);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (bound) unbindService(connection);
        bound = false;
        service = null;
        super.onDestroy();
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (dimmed && action == MotionEvent.ACTION_DOWN) {
            setDimmed(false);
            swallowGesture = true;
        }
        if (swallowGesture) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) swallowGesture = false;
            return true;
        }
        ui.removeCallbacks(dim);
        ui.postDelayed(dim, AppSettings.DIM_TIMEOUT_MS);
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    private void setDimmed(boolean dim) {
        dimmed = dim;
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        // 0 = lowest backlight the platform allows; public APIs cannot switch the panel fully off
        // while keeping touch input alive.
        lp.screenBrightness = dim ? 0f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        lp.buttonBrightness = dim ? 0f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(lp);
        blackout.setVisibility(dim ? View.VISIBLE : View.GONE);
        ui.removeCallbacks(this.dim);
        holdScreen(dim);
        if (dim) {
            ui.removeCallbacks(refresh);
            preview.setImageDrawable(null); // free the bitmap; nothing is drawn while dark
            shownSeq = -1;
        } else {
            ui.postDelayed(this.dim, AppSettings.DIM_TIMEOUT_MS);
            tick = 0;
            refresh.run();
        }
    }

    /** Dark and "screen off" asked for: stop holding the screen on, so the device's timeout switches it off. */
    private void holdScreen(boolean dark) {
        if (needsCamera() && !(dark && ScreenOff.wanted(this))) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    /** One place for both ways of updating: from the Internet, or sent from a browser on the home network. */
    private void showUpdateDialog() {
        if (service == null || service.updates() == null) return;
        final UpdateManager u = service.updates();
        final String action = u.primaryAction();
        String actionLabel = "install".equals(action) ? getString(R.string.update_do_install)
                : "download".equals(action) ? getString(R.string.update_do_download) : getString(R.string.update_do_check);
        new AlertDialog.Builder(this)
                .setTitle(R.string.update_title)
                .setMessage(u.dialogText())
                .setPositiveButton(actionLabel, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        String msg = service == null ? null : service.updateAction(action);
                        // null = started; the status text and the button show the progress.
                        if (msg != null) Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
                        updateUpdateButton();
                    }
                })
                .setNeutralButton(R.string.update_from_browser, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        showPushCode();
                    }
                })
                .setNegativeButton(R.string.close, null)
                .show();
    }

    /** Opens the browser entrance and shows its one-time code (on this screen only). */
    private void showPushCode() {
        if (service == null || service.updates() == null) return;
        UpdateManager u = service.updates();
        String code = u.openPushWindow();
        long min = u.pushRemainingMs() / 60_000 + 1;
        String msg = "同じ Wi-Fi のパソコンやスマホのブラウザで " + service.url() + " を開き、「アプリの更新」欄で新しい APK を選んで、次のコードを入力して送ってください。\n\n"
                + "コード: " + (code == null ? "—" : code) + "\n\nあと約" + min + "分・1回だけ使えます（5回間違えると終了）。"
                + "同じ署名の APK だけ受け付けます。送信が終わると、この画面の「更新」ボタンから導入できます。";
        new AlertDialog.Builder(this)
                .setTitle(R.string.update_code_title)
                .setMessage(msg)
                .setPositiveButton(android.R.string.ok, null)
                .show();
        updateUpdateButton();
    }

    private void warnOffIsNotKept(boolean on) {
        if (!on) Toast.makeText(this, R.string.monitor_off_until_start, Toast.LENGTH_LONG).show();
    }

    private void updateMonitorButton() {
        if (service != null) monitorButton.setText(service.monitoring() ? R.string.monitor_off : R.string.monitor_on);
    }

    private void updateUpdateButton() {
        if (service != null && service.updates() != null) updateButton.setText(service.updates().buttonLabel());
    }

    private void hideSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }
}
