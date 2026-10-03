package com.z4motioncam;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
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
    }

    @Override
    public void onBackPressed() {
        // The home screen is the bottom of the task: there is nothing to go back to.
    }
}
