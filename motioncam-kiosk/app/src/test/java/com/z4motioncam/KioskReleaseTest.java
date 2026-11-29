package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class KioskReleaseTest {
    private static final long T0 = 1_000_000_000_000L;

    @Test
    public void notReleasedByDefault() {
        KioskRelease r = new KioskRelease(0);
        assertFalse(r.active(T0));
        assertFalse(r.expired(T0));
        assertEquals(0, r.remainingMs(T0));
    }

    @Test
    public void lastsExactlyTenMinutes() {
        assertEquals(10 * 60_000L, KioskRelease.DURATION_MS);
        KioskRelease r = new KioskRelease(0);
        r.start(T0);
        assertTrue(r.active(T0));
        assertTrue(r.active(T0 + KioskRelease.DURATION_MS - 1));
        assertEquals(1, r.remainingMs(T0 + KioskRelease.DURATION_MS - 1));
        assertFalse(r.expired(T0 + KioskRelease.DURATION_MS - 1));
        assertFalse(r.active(T0 + KioskRelease.DURATION_MS));
        assertTrue(r.expired(T0 + KioskRelease.DURATION_MS));
        assertEquals(0, r.remainingMs(T0 + KioskRelease.DURATION_MS));
    }

    @Test
    public void clearedReleaseIsNeitherActiveNorExpired() {
        KioskRelease r = new KioskRelease(0);
        r.start(T0);
        r.clear();
        assertFalse(r.active(T0 + 1));
        assertFalse(r.expired(T0 + KioskRelease.DURATION_MS * 2));
        assertEquals(0, r.until());
    }

    @Test
    public void survivesBeingSavedAndRestored() {
        KioskRelease r = new KioskRelease(0);
        r.start(T0);
        KioskRelease restored = new KioskRelease(r.until());
        assertTrue(restored.active(T0 + 5 * 60_000L));
        assertEquals(5 * 60_000L, restored.remainingMs(T0 + 5 * 60_000L));
    }

    @Test
    public void settingTheClockBackEndsTheRelease() {
        KioskRelease r = new KioskRelease(0);
        r.start(T0);
        // A day back: the end would look 24 hours away, which is more than a release can last.
        long now = T0 - 24 * 3600_000L;
        assertFalse(r.active(now));
        assertTrue(r.expired(now));
    }

    @Test
    public void startingAgainRestartsTheTimer() {
        KioskRelease r = new KioskRelease(0);
        r.start(T0);
        r.start(T0 + 9 * 60_000L);
        assertTrue(r.active(T0 + 15 * 60_000L));
        assertTrue(r.expired(T0 + 19 * 60_000L));
    }
}
