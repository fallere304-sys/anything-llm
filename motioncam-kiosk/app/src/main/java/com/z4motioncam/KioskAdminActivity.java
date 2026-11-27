package com.z4motioncam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Kiosk management, behind the PIN: first-time setup, temporary release (to reach the device's own
 * settings, e.g. to add a Google account), changing the PIN, and removing the kiosk completely.
 * It is only reachable from the phone itself; no web endpoint touches any of this.
 */
public class KioskAdminActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout column;
    private TextView state;
    private TextView hint;
    private Button releaseButton;
    private Button settingsButton;
    private Button relockButton;
    /** The PIN was entered on this screen (otherwise it was opened during a release, which a PIN started). */
    private boolean pinOk;
    private boolean built;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            ui.removeCallbacks(this);
            refresh();
            if (built) ui.postDelayed(this, 1000L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.BLACK);
        column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(32, 24, 32, 24);
        scroll.addView(column);
        setContentView(scroll);
        enter();
    }

    private void enter() {
        if (!Kiosk.isDeviceOwner(this)) {
            showMessage(getString(R.string.kiosk_not_owner));
        } else if (!Kiosk.enabled(this)) {
            buildSetup();
        } else if (Kiosk.released(this)) {
            buildAdmin();
        } else {
            KioskUi.askPin(this, R.string.kiosk_pin_title, new KioskUi.Callback() {
                @Override
                public void ok() {
                    pinOk = true;
                    buildAdmin();
                }

                @Override
                public void cancel() {
                    finish();
                }
            });
        }
    }

    private TextView text(String s, int sp) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(Color.WHITE);
        t.setPadding(0, 12, 0, 12);
        return t;
    }

    private Button add(int textRes, View.OnClickListener l) {
        Button b = KioskUi.bigButton(this, textRes, l);
        column.addView(b, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        return b;
    }

    private void showMessage(String message) {
        column.removeAllViews();
        column.addView(text(message, 20));
        add(R.string.kiosk_back, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
    }

    // ---- first-time setup ----

    private void buildSetup() {
        column.removeAllViews();
        column.addView(text(getString(R.string.kiosk_setup_title), 26));
        column.addView(text(getString(R.string.kiosk_setup_message), 18));
        final EditText one = KioskUi.pinField(this, R.string.kiosk_pin_new);
        final EditText two = KioskUi.pinField(this, R.string.kiosk_pin_again);
        column.addView(one);
        column.addView(two);
        add(R.string.kiosk_setup_start, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String a = one.getText().toString();
                if (!KioskPin.valid(a)) {
                    KioskUi.toast(KioskAdminActivity.this, getString(R.string.kiosk_pin_invalid));
                } else if (!a.equals(two.getText().toString())) {
                    KioskUi.toast(KioskAdminActivity.this, getString(R.string.kiosk_pin_mismatch));
                } else {
                    String err = Kiosk.enable(KioskAdminActivity.this, a);
                    if (err != null) KioskUi.toast(KioskAdminActivity.this, getString(R.string.kiosk_error, err));
                    startActivity(new Intent(KioskAdminActivity.this, KioskHomeActivity.class));
                    finish();
                }
            }
        });
        add(R.string.kiosk_setup_later, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
    }

    // ---- management ----

    private void buildAdmin() {
        column.removeAllViews();
        column.addView(text(getString(R.string.kiosk_admin_title), 26));
        state = text("", 20);
        hint = text(getString(R.string.kiosk_released_hint), 16);
        column.addView(state);
        column.addView(hint);
        releaseButton = add(R.string.kiosk_release, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Kiosk.startRelease(KioskAdminActivity.this);
                refresh();
            }
        });
        settingsButton = add(R.string.kiosk_open_settings, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Settings.ACTION_SETTINGS));
                } catch (ActivityNotFoundException e) {
                    KioskUi.toast(KioskAdminActivity.this, e.getMessage());
                }
            }
        });
        relockButton = add(R.string.kiosk_relock, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Kiosk.endRelease(KioskAdminActivity.this);
                Kiosk.enterIfNeeded(KioskAdminActivity.this);
                leave();
            }
        });
        add(R.string.kiosk_change_pin, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                changePin();
            }
        });
        add(R.string.kiosk_disable, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (pinOk) {
                    confirmDisable();
                    return;
                }
                // Opened during a release without the PIN: removing the kiosk still needs it.
                KioskUi.askPin(KioskAdminActivity.this, R.string.kiosk_pin_title, new KioskUi.Callback() {
                    @Override
                    public void ok() {
                        pinOk = true;
                        confirmDisable();
                    }

                    @Override
                    public void cancel() {
                        // stay on this screen
                    }
                });
            }
        });
        add(R.string.kiosk_back, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                leave();
            }
        });
        built = true;
        refresh();
        ui.postDelayed(tick, 1000L);
    }

    /** Back to the home screen (the bottom of the task). */
    private void leave() {
        startActivity(new Intent(this, KioskHomeActivity.class));
        finish();
    }

    private void refresh() {
        if (!built) return;
        Kiosk.endReleaseIfExpired(this);
        boolean rel = Kiosk.released(this);
        if (!rel && !pinOk) {
            // The release ended and the PIN was not asked on this screen: back to the locked home screen.
            leave();
            return;
        }
        // The release may run out while this screen stays open: lock it again (no-op while locked).
        if (!rel) Kiosk.enterIfNeeded(this);
        if (rel) {
            long s = Kiosk.releaseRemainingMs(this) / 1000L;
            state.setText(getString(R.string.kiosk_state_released, s / 60, s % 60));
        } else {
            state.setText(R.string.kiosk_state_on);
        }
        hint.setVisibility(rel ? View.VISIBLE : View.GONE);
        releaseButton.setVisibility(rel ? View.GONE : View.VISIBLE);
        settingsButton.setVisibility(rel ? View.VISIBLE : View.GONE);
        relockButton.setVisibility(rel ? View.VISIBLE : View.GONE);
    }

    private void changePin() {
        KioskUi.askPin(this, R.string.kiosk_pin_current, new KioskUi.Callback() {
            @Override
            public void ok() {
                LinearLayout box = new LinearLayout(KioskAdminActivity.this);
                box.setOrientation(LinearLayout.VERTICAL);
                box.setPadding(32, 16, 32, 0);
                final EditText one = KioskUi.pinField(KioskAdminActivity.this, R.string.kiosk_pin_new);
                final EditText two = KioskUi.pinField(KioskAdminActivity.this, R.string.kiosk_pin_again);
                box.addView(one);
                box.addView(two);
                new AlertDialog.Builder(KioskAdminActivity.this)
                        .setTitle(R.string.kiosk_change_pin)
                        .setView(box)
                        .setPositiveButton(R.string.kiosk_ok, new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int which) {
                                String a = one.getText().toString();
                                if (!KioskPin.valid(a)) {
                                    KioskUi.toast(KioskAdminActivity.this, getString(R.string.kiosk_pin_invalid));
                                } else if (!a.equals(two.getText().toString())) {
                                    KioskUi.toast(KioskAdminActivity.this, getString(R.string.kiosk_pin_mismatch));
                                } else {
                                    Kiosk.changePin(KioskAdminActivity.this, a);
                                    KioskUi.toast(KioskAdminActivity.this, getString(R.string.kiosk_pin_changed));
                                }
                            }
                        })
                        .setNegativeButton(R.string.cancel, null)
                        .show();
            }

            @Override
            public void cancel() {
                // stay on this screen
            }
        });
    }

    /** Two confirmations, then everything is taken off. */
    private void confirmDisable() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.kiosk_disable_title1)
                .setMessage(R.string.kiosk_disable_msg1)
                .setPositiveButton(R.string.kiosk_ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        new AlertDialog.Builder(KioskAdminActivity.this)
                                .setTitle(R.string.kiosk_disable_title2)
                                .setMessage(R.string.kiosk_disable_msg2)
                                .setPositiveButton(R.string.kiosk_disable_ok, new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface d2, int which2) {
                                        String err = Kiosk.disableCompletely(KioskAdminActivity.this);
                                        KioskUi.toast(KioskAdminActivity.this, err == null
                                                ? getString(R.string.kiosk_disabled_done)
                                                : getString(R.string.kiosk_error, err));
                                        startActivity(new Intent(KioskAdminActivity.this, MainActivity.class));
                                        finish();
                                    }
                                })
                                .setNegativeButton(R.string.cancel, null)
                                .show();
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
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
        if (built) ui.postDelayed(tick, 1000L);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(tick);
        super.onPause();
    }
}
