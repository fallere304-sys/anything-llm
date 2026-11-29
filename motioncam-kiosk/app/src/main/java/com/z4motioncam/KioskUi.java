package com.z4motioncam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.text.InputFilter;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Toast;

/** Small helpers for the kiosk screens, which are built in code (a few large buttons, no layout files). */
final class KioskUi {
    interface Callback {
        void ok();

        void cancel();
    }

    private KioskUi() {}

    static EditText pinField(Activity a, int hintRes) {
        EditText e = new EditText(a);
        e.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        e.setFilters(new InputFilter[] {new InputFilter.LengthFilter(KioskPin.MAX_DIGITS)});
        e.setHint(hintRes);
        e.setTextSize(24);
        return e;
    }

    static Button bigButton(Activity a, int textRes, View.OnClickListener l) {
        Button b = new Button(a);
        b.setText(textRes);
        b.setTextSize(24);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    static void toast(Activity a, String text) {
        Toast.makeText(a, text, Toast.LENGTH_LONG).show();
    }

    private static int minutes(long ms) {
        return (int) Math.max(1, (ms + 59_999L) / 60_000L);
    }

    /** Asks for the PIN; wrong entries are counted (Kiosk), the dialog comes back until it is right, cancelled or locked. */
    static void askPin(final Activity a, final int titleRes, final Callback cb) {
        long locked = Kiosk.lockRemainingMs(a);
        if (locked > 0) {
            toast(a, a.getString(R.string.kiosk_pin_locked, minutes(locked)));
            cb.cancel();
            return;
        }
        final EditText input = pinField(a, R.string.kiosk_pin_hint);
        new AlertDialog.Builder(a)
                .setTitle(titleRes)
                .setView(input)
                .setCancelable(false)
                .setPositiveButton(R.string.kiosk_ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        Kiosk.PinCheck r = Kiosk.checkPin(a, input.getText().toString());
                        switch (r.result) {
                            case OK:
                                cb.ok();
                                break;
                            case LOCKED:
                                toast(a, a.getString(R.string.kiosk_pin_locked, minutes(r.lockRemainingMs)));
                                cb.cancel();
                                break;
                            default:
                                toast(a, a.getString(R.string.kiosk_pin_wrong, r.attemptsLeft,
                                        (int) (PinLockout.LOCK_MS / 60_000L)));
                                askPin(a, titleRes, cb);
                                break;
                        }
                    }
                })
                .setNegativeButton(R.string.cancel, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        cb.cancel();
                    }
                })
                .show();
    }
}
