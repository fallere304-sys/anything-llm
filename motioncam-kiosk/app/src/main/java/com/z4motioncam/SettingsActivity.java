package com.z4motioncam;

import android.app.Activity;
import android.os.Bundle;
import android.preference.PreferenceFragment;

/** Framework preferences only (no AndroidX); changes are applied when returning to the main screen. */
public class SettingsActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState == null) {
            getFragmentManager().beginTransaction()
                    .replace(android.R.id.content, new Prefs())
                    .commit();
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
        Kiosk.enterIfNeeded(this);
    }

    public static class Prefs extends PreferenceFragment {
        @Override
        public void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            addPreferencesFromResource(R.xml.preferences);
        }
    }
}
