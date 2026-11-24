package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;

import org.junit.Test;

public class KioskUpdateGateTest {
    private static final long T0 = 1_000_000_000_000L;

    @Test
    public void fullKioskWidensForTheUpdateWhetherPinnedOrNot() {
        assertEquals(KioskUpdateGate.Step.WIDEN, KioskUpdateGate.stepFor(true, false, true));
        assertEquals(KioskUpdateGate.Step.WIDEN, KioskUpdateGate.stepFor(true, false, false));
    }

    @Test
    public void simpleKioskLeavesThePinningOnlyWhilePinned() {
        assertEquals(KioskUpdateGate.Step.UNPIN_FIRST, KioskUpdateGate.stepFor(false, true, true));
        assertEquals(KioskUpdateGate.Step.NONE, KioskUpdateGate.stepFor(false, true, false));
    }

    @Test
    public void noKioskMeansNothingChanges() {
        assertEquals(KioskUpdateGate.Step.NONE, KioskUpdateGate.stepFor(false, false, false));
        // A stale "pinned" (some other app pinned the screen) is none of the kiosk's business.
        assertEquals(KioskUpdateGate.Step.NONE, KioskUpdateGate.stepFor(false, false, true));
    }

    @Test
    public void allowListHasThisAppFirstAndEachInstallerOnce() {
        assertEquals(Arrays.asList("me", "com.android.packageinstaller", "com.google.android.packageinstaller"),
                KioskUpdateGate.allowList("me", Arrays.asList("com.android.packageinstaller",
                        "com.android.packageinstaller", "com.google.android.packageinstaller")));
        assertEquals(Collections.singletonList("me"), KioskUpdateGate.allowList("me", null));
        assertEquals(Collections.singletonList("me"), KioskUpdateGate.allowList("me", Arrays.asList("me", "", "  ", null)));
    }

    @Test
    public void windowLastsFifteenMinutes() {
        assertEquals(15 * 60_000L, KioskUpdateGate.WINDOW_MS);
        long until = T0 + KioskUpdateGate.WINDOW_MS;
        assertTrue(KioskUpdateGate.active(T0, until));
        assertTrue(KioskUpdateGate.active(until - 1, until));
        assertFalse(KioskUpdateGate.active(until, until));
        assertTrue(KioskUpdateGate.expired(until, until));
        assertFalse(KioskUpdateGate.expired(until - 1, until));
    }

    @Test
    public void noWindowIsNeitherActiveNorExpired() {
        assertFalse(KioskUpdateGate.active(T0, 0));
        assertFalse(KioskUpdateGate.expired(T0, 0));
    }

    @Test
    public void aClockSetBackEndsTheWindow() {
        long until = T0 + KioskUpdateGate.WINDOW_MS;
        long now = T0 - 24 * 3600_000L;
        assertFalse(KioskUpdateGate.active(now, until));
        assertTrue(KioskUpdateGate.expired(now, until));
    }

    @Test
    public void aScreenReturningDuringTheGraceDoesNotEndTheWindow() {
        long until = T0 + KioskUpdateGate.WINDOW_MS;
        assertFalse(KioskUpdateGate.endEarly(T0 + 1_000, T0, until));
        assertFalse(KioskUpdateGate.endEarly(T0 + KioskUpdateGate.GRACE_MS - 1, T0, until));
        assertTrue(KioskUpdateGate.endEarly(T0 + KioskUpdateGate.GRACE_MS, T0, until));
    }

    @Test
    public void earlyEndNeedsAnOpenWindow() {
        assertFalse(KioskUpdateGate.endEarly(T0 + 60_000, T0, 0));
        assertFalse(KioskUpdateGate.endEarly(T0 + KioskUpdateGate.WINDOW_MS + 1, T0, T0 + KioskUpdateGate.WINDOW_MS));
        assertFalse(KioskUpdateGate.endEarly(T0 + 60_000, 0, T0 + KioskUpdateGate.WINDOW_MS));
    }
}
