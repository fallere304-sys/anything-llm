package com.z4motioncam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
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
 * It serves both forms of the kiosk (full = device owner, simple = no PC). It is only reachable from the
 * phone itself; no web endpoint touches any of this.
 */
public class KioskAdminActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout column;
    private TextView state;
    private TextView hint;
    private TextView prepareTitle;
    private TextView pinningLine;
    private TextView homeLine;
    private Button pinSettingsButton;
    private Button homeSettingsButton;
    private Button pinNowButton;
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
        if (!Kiosk.enabled(this)) {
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

    // ---- first-time setup (full when this app is the device owner, otherwise simple) ----

    private void buildSetup() {
        final boolean full = Kiosk.isDeviceOwner(this);
        column.removeAllViews();
        column.addView(text(getString(full ? R.string.kiosk_setup_title : R.string.kiosk_simple_setup_title), 26));
        column.addView(text(full ? getString(R.string.kiosk_setup_message)
                : getString(R.string.kiosk_simple_setup_message, SimpleKiosk.exitHint(Build.VERSION.SDK_INT)), 18));
        final EditText one = KioskUi.pinField(this, R.string.kiosk_pin_new);
        final EditText two = KioskUi.pinField(this, R.string.kiosk_pin_again);
        column.addView(one);
        column.addView(two);
        add(full ? R.string.kiosk_setup_start : R.string.kiosk_simple_start, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String a = one.getText().toString();
                if (!KioskPin.valid(a)) {
                    KioskUi.toast(KioskAdminActivity.this, getString(R.string.kiosk_pin_invalid));
                } else if (!a.equals(two.getText().toString())) {
                    KioskUi.toast(KioskAdminActivity.this, getString(R.string.kiosk_pin_mismatch));
                } else if (full) {
                    String err = Kiosk.enable(KioskAdminActivity.this, a);
                    if (err != null) KioskUi.toast(KioskAdminActivity.this, getString(R.string.kiosk_error, err));
                    startActivity(new Intent(KioskAdminActivity.this, KioskHomeActivity.class));
                    finish();
                } else {
                    String err = Kiosk.enableSimple(KioskAdminActivity.this, a);
                    if (err != null) KioskUi.toast(KioskAdminActivity.this, getString(R.string.kiosk_error, err));
                    // On to the checklist: the two device settings come before the first pinning.
                    pinOk = true;
                    buildAdmin();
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

        if (Kiosk.simpleEnabled(this)) {
            prepareTitle = text(getString(R.string.kiosk_prepare_title), 18);
            pinningLine = text("", 15);
            homeLine = text("", 15);
            column.addView(prepareTitle);
            column.addView(pinningLine);
            pinSettingsButton = add(R.string.kiosk_open_pin_settings, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    open(new Intent(Settings.ACTION_SECURITY_SETTINGS));
                }
            });
            column.addView(homeLine);
            homeSettingsButton = add(R.string.kiosk_open_home_settings, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    try {
                        startActivity(new Intent(Settings.ACTION_HOME_SETTINGS));
                    } catch (ActivityNotFoundException e) {
                        // No settings screen for it: the home chooser lets the user pick "always".
                        open(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME));
                    }
                }
            });
            pinNowButton = add(R.string.kiosk_pin_now, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    KioskUi.toast(KioskAdminActivity.this, getString(R.string.kiosk_pin_hint_after));
                    Kiosk.requestPin(KioskAdminActivity.this);
                }
            });
        }
        if (Kiosk.simpleEnabled(this) && Kiosk.isDeviceOwner(this)) {
            add(R.string.kiosk_upgrade_full, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    String err = Kiosk.upgradeToFull(KioskAdminActivity.this);
                    if (err != null) KioskUi.toast(KioskAdminActivity.this, getString(R.string.kiosk_error, err));
                    leave();
                }
            });
        }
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
                open(new Intent(Settings.ACTION_SETTINGS));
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
        add(Kiosk.simpleEnabled(this) ? R.string.kiosk_disable_simple : R.string.kiosk_disable, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmDisable();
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

    private void open(Intent i) {
        try {
            startActivity(i);
        } catch (ActivityNotFoundException e) {
            KioskUi.toast(this, String.valueOf(e.getMessage()));
        }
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
        boolean simple = Kiosk.simpleEnabled(this);
        boolean pinned = Kiosk.pinned(this);
        if (rel) {
            long s = Kiosk.releaseRemainingMs(this) / 1000L;
            state.setText(getString(R.string.kiosk_state_released, s / 60, s % 60));
        } else if (simple) {
            state.setText(pinned ? R.string.kiosk_state_simple_pinned : R.string.kiosk_state_simple_unpinned);
        } else {
            state.setText(R.string.kiosk_state_on);
        }
        hint.setVisibility(rel ? View.VISIBLE : View.GONE);
        releaseButton.setVisibility(rel ? View.GONE : View.VISIBLE);
        settingsButton.setVisibility(rel ? View.VISIBLE : View.GONE);
        relockButton.setVisibility(rel ? View.VISIBLE : View.GONE);
        if (simple) {
            Boolean pinning = Kiosk.screenPinningSetting(this);
            boolean homeOk = Kiosk.homeIsThisApp(this);
            pinningLine.setText(pinning == null ? R.string.kiosk_prepare_pinning_unknown
                    : pinning ? R.string.kiosk_prepare_pinning_on : R.string.kiosk_prepare_pinning_off);
            homeLine.setText(homeOk ? R.string.kiosk_prepare_home_on : R.string.kiosk_prepare_home_off);
            // The device's own settings cannot be opened from a pinned screen.
            int vis = pinned ? View.GONE : View.VISIBLE;
            prepareTitle.setVisibility(View.VISIBLE);
            pinSettingsButton.setVisibility(vis);
            homeSettingsButton.setVisibility(vis);
            pinNowButton.setVisibility(!rel && !pinned ? View.VISIBLE : View.GONE);
        }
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
        final boolean simple = Kiosk.simpleEnabled(this);
        new AlertDialog.Builder(this)
                .setTitle(simple ? R.string.kiosk_disable_simple : R.string.kiosk_disable_title1)
                .setMessage(simple ? R.string.kiosk_disable_simple_msg1 : R.string.kiosk_disable_msg1)
                .setPositiveButton(R.string.kiosk_ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        new AlertDialog.Builder(KioskAdminActivity.this)
                                .setTitle(R.string.kiosk_disable_title2)
                                .setMessage(simple ? R.string.kiosk_disable_simple_msg2 : R.string.kiosk_disable_msg2)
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
        // While the simple kiosk is being set up the screen must not pin by itself: the device settings come first.
        if (!(Kiosk.simpleEnabled(this) && !Kiosk.released(this) && !Kiosk.pinned(this) && built)) {
            Kiosk.enterIfNeeded(this);
        }
        if (built) ui.postDelayed(tick, 1000L);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(tick);
        super.onPause();
    }
}
