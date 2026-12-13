package com.z4motioncam;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;

/**
 * The home screen while the kiosk is on: two large buttons, nothing else. It is declared disabled
 * in the manifest and switched on by {@link Kiosk#apply}, so without the kiosk it never shows up
 * as a launcher choice.
 */
public class KioskHomeActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    /**
     * Left untouched, the switch screen gives way to the dark status screen. The device may never turn
     * its screen off while charging, so without this a restart at night would leave it lit.
     */
    private final Runnable toDarkCamera = new Runnable() {
        @Override
        public void run() {
            startActivity(new Intent(KioskHomeActivity.this, MainActivity.class)
                    .putExtra(MainActivity.EXTRA_START_DARK, true));
        }
    };

    /** Put up by Android itself right after the daily restart: stays dark and hands over at once. */
    private boolean afterRestart;
    /** On the way to the monitoring screen: stay dark until it has covered this one. */
    private boolean handingOver;

    private void setBrightness(float value) {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = value;
        lp.buttonBrightness = value;
        getWindow().setAttributes(lp);
    }

    private void restartIdleTimer() {
        ui.removeCallbacks(toDarkCamera);
        ui.postDelayed(toDarkCamera, AppSettings.DIM_TIMEOUT_MS);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        row.setBackgroundColor(Color.BLACK);
        row.setPadding(24, 24, 24, 24);

        Button camera = KioskUi.bigButton(this, R.string.kiosk_home_camera, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(KioskHomeActivity.this, MainActivity.class));
            }
        });
        Button admin = KioskUi.bigButton(this, R.string.kiosk_home_admin, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(KioskHomeActivity.this, KioskAdminActivity.class));
            }
        });
        for (Button b : new Button[] {camera, admin}) {
            b.setTextSize(32);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
            lp.setMargins(16, 16, 16, 16);
            row.addView(b, lp);
        }
        setContentView(row);
        afterRestart = App.afterDailyRestart(this);
        // Before the first frame: no bright buttons at 05:00, or when a crash restarts the app at night.
        if (afterRestart || (App.start.handoverPending(SystemClock.elapsedRealtime()) && monitors())) setBrightness(0f);
    }

    /** False in viewer-only mode: there is no monitoring to go to. */
    private boolean monitors() {
        return AppSettings.load(this).cameraEnabled();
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
        Kiosk.enterIfNeeded(this);
        // Power on, app start: monitoring, not this screen. (Viewer-only: just the dark screen at 05:00.)
        handingOver = (App.start.takeHandover(SystemClock.elapsedRealtime()) && monitors()) || (afterRestart && App.afterDailyRestart(this));
        afterRestart = false;
        if (handingOver) {
            toDarkCamera.run();
        } else {
            setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE);
            restartIdleTimer();
        }
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(toDarkCamera);
        if (!handingOver) setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE);
        super.onPause();
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE);
        restartIdleTimer();
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public void onBackPressed() {
        // The home screen is the bottom of the task: there is nothing to go back to.
    }
}
