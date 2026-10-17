package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class KioskPolicyTest {
    @Test
    public void android5HasLockTaskButNoStatusBarOrKeyguardSwitch() {
        KioskPolicy p = KioskPolicy.forApi(21);
        assertTrue(p.lockTask);
        assertFalse(p.statusBarDisabled);
        assertFalse(p.keyguardDisabled);
        KioskPolicy p22 = KioskPolicy.forApi(22);
        assertTrue(p22.lockTask);
        assertFalse(p22.statusBarDisabled);
    }

    @Test
    public void statusBarAndKeyguardSwitchesStartAtApi23() {
        for (int api : new int[] {23, 24, 25, 28, 34}) {
            KioskPolicy p = KioskPolicy.forApi(api);
            assertTrue("api " + api, p.lockTask);
            assertTrue("api " + api, p.statusBarDisabled);
            assertTrue("api " + api, p.keyguardDisabled);
        }
    }

    @Test
    public void nothingBelowApi21() {
        assertFalse(KioskPolicy.forApi(19).lockTask);
        assertFalse(KioskPolicy.forApi(19).statusBarDisabled);
    }

    @Test
    public void restrictionsAreExactlyTheTwoWanted() {
        assertEquals(2, KioskPolicy.RESTRICTIONS.size());
        assertTrue(KioskPolicy.RESTRICTIONS.contains("no_install_unknown_sources"));
        assertTrue(KioskPolicy.RESTRICTIONS.contains("no_add_user"));
    }

    @Test
    public void restrictionsThatWouldBlockRecoveryAreNeverSet() {
        // accounts must stay re-addable, adb must keep updating the app, a factory reset is the last way out
        for (String never : new String[] {"no_modify_accounts", "no_install_apps", "no_debugging_features", "no_factory_reset"}) {
            assertTrue(KioskPolicy.NEVER.contains(never));
            assertFalse(never, KioskPolicy.RESTRICTIONS.contains(never));
        }
    }

    @Test
    public void keepFrontIsUntouchedWithoutTheKiosk() {
        assertEquals(KioskPolicy.KeepFrontMode.NORMAL, KioskPolicy.keepFrontMode(false, false, false));
        // A stale "released" or "pinned" state means nothing when the kiosk is off.
        assertEquals(KioskPolicy.KeepFrontMode.NORMAL, KioskPolicy.keepFrontMode(false, true, false));
        assertEquals(KioskPolicy.KeepFrontMode.NORMAL, KioskPolicy.keepFrontMode(false, false, true));
    }

    @Test
    public void pinnedKioskOnlyReactsToTheScreenSleeping() {
        assertEquals(KioskPolicy.KeepFrontMode.SCREEN_OFF_ONLY, KioskPolicy.keepFrontMode(true, false, true));
    }

    @Test
    public void kioskThatIsNotPinnedKeepsTheNormalBringToFront() {
        // A simple kiosk left by the system gesture, or not confirmed yet: other apps can cover the app.
        assertEquals(KioskPolicy.KeepFrontMode.NORMAL, KioskPolicy.keepFrontMode(true, false, false));
    }

    @Test
    public void releasedKioskLeavesTheFrontAlone() {
        assertEquals(KioskPolicy.KeepFrontMode.SUSPENDED, KioskPolicy.keepFrontMode(true, true, false));
        assertEquals(KioskPolicy.KeepFrontMode.SUSPENDED, KioskPolicy.keepFrontMode(true, true, true));
    }

    @Test
    public void keepFrontResetForgetsTheHiddenTimer() {
        // What the service does while locked or released: the hidden timer must not carry over.
        KeepFront k = new KeepFront();
        assertEquals(KeepFront.Action.NONE, k.check(0, false, true));
        k.reset();
        // Without the reset this would be a relaunch (hidden for 60 s); after it the timer starts again.
        assertEquals(KeepFront.Action.NONE, k.check(60_000, false, true));
        assertEquals(KeepFront.Action.RELAUNCH, k.check(120_000, false, true));
    }

    @Test
    public void kioskStateIsNotInTheRemoteSettingsList() {
        // The LAN / remote settings API can only change the keys of SettingsSpec.FIELDS.
        for (SettingsSpec.Field f : SettingsSpec.FIELDS) {
            String key = f.key.toLowerCase(java.util.Locale.US);
            assertFalse(key, key.contains("kiosk"));
            assertFalse(key, key.contains("pin"));
            assertFalse(key, key.contains("device_owner"));
            assertFalse(key, key.contains("released"));
        }
    }
}
