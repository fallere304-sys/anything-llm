package com.z4motioncam;

import android.content.Context;
import android.preference.EditTextPreference;
import android.util.AttributeSet;
import android.view.View;
import android.widget.Toast;

/**
 * The remote-access password field: the stored value is a hash, so the box always opens empty and
 * a new password is hashed before it is saved. Leaving it empty keeps the current password.
 */
public class PasswordPreference extends EditTextPreference {
    public PasswordPreference(Context c, AttributeSet a, int defStyle) {
        super(c, a, defStyle);
    }

    public PasswordPreference(Context c, AttributeSet a) {
        super(c, a);
    }

    public PasswordPreference(Context c) {
        super(c);
    }

    @Override
    protected void onBindDialogView(View view) {
        super.onBindDialogView(view);
        getEditText().setText("");
    }

    @Override
    protected void onDialogClosed(boolean positive) {
        if (!positive) return;
        String typed = getEditText().getText().toString();
        if (typed.isEmpty()) return; // keep the current password
        if (typed.length() < RemoteAccess.MIN_PASSWORD_LENGTH) {
            Toast.makeText(getContext(), "パスワードは" + RemoteAccess.MIN_PASSWORD_LENGTH + "文字以上にしてください", Toast.LENGTH_LONG).show();
            return;
        }
        if (callChangeListener(typed)) persistString(PasswordHash.hash(typed));
    }
}
