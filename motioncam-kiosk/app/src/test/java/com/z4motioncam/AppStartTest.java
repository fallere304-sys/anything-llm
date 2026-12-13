package com.z4motioncam;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AppStartTest {
    private static final String MAIN = "android.intent.action.MAIN";

    @Test
    public void switchScreenHandsOverOnceRightAfterTheStart() {
        AppStart s = new AppStart(10_000L);
        assertTrue(s.takeHandover(12_000L));
        assertFalse(s.takeHandover(13_000L));
    }

    @Test
    public void switchScreenFirstShownMuchLaterStays() {
        AppStart s = new AppStart(10_000L);
        assertFalse(s.takeHandover(10_000L + AppStart.HANDOVER_MS));
        assertFalse(s.takeHandover(11_000L));
    }

    @Test
    public void switchScreenAskedForFromTheStatusScreenStays() {
        AppStart s = new AppStart(10_000L);
        s.monitoringShown(); // the process was started elsewhere and the status screen came first
        assertFalse(s.takeHandover(12_000L));
    }

    @Test
    public void tappingTheIconStartsTheApp() {
        assertTrue(AppStart.openedByPerson(MAIN, true, false));
    }

    @Test
    public void ownScreensAlarmsAndTheNotificationDoNot() {
        assertFalse(AppStart.openedByPerson(null, false, false));
        assertFalse(AppStart.openedByPerson(MAIN, false, false));
        assertFalse(AppStart.openedByPerson(null, true, false));
    }

    @Test
    public void screenBuiltAgainByAndroidDoesNot() {
        assertFalse(AppStart.openedByPerson(MAIN, true, true));
    }

    @Test
    public void askingWhetherAHandoverIsPendingDoesNotUseItUp() {
        AppStart s = new AppStart(10_000L);
        assertTrue(s.handoverPending(10_000L));
        assertTrue(s.takeHandover(11_000L));
        assertFalse(s.handoverPending(11_000L));
        assertTrue(s.justStarted(11_000L));
        assertFalse(s.justStarted(10_000L + AppStart.HANDOVER_MS));
    }
}
