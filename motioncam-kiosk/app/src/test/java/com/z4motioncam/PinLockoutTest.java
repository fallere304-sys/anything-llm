package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PinLockoutTest {
    private static final long T0 = 1_000_000_000_000L;

    @Test
    public void fourWrongEntriesDoNotLockButTheFifthDoes() {
        PinLockout l = new PinLockout(0, 0);
        for (int i = 1; i < PinLockout.MAX_FAILURES; i++) {
            assertEquals(PinLockout.Result.WRONG, l.attempt(false, T0 + i));
            assertFalse(l.isLocked(T0 + i));
            assertEquals(PinLockout.MAX_FAILURES - i, l.attemptsLeft());
        }
        assertEquals(PinLockout.Result.LOCKED, l.attempt(false, T0 + 10));
        assertTrue(l.isLocked(T0 + 11));
        assertEquals(PinLockout.LOCK_MS - 1, l.remainingMs(T0 + 11));
    }

    @Test
    public void whileLockedEvenTheRightPinIsRefusedAndNothingIsCounted() {
        PinLockout l = new PinLockout(0, 0);
        for (int i = 0; i < PinLockout.MAX_FAILURES; i++) l.attempt(false, T0);
        assertEquals(PinLockout.Result.LOCKED, l.attempt(true, T0 + 1000));
        assertEquals(PinLockout.Result.LOCKED, l.attempt(false, T0 + 2000));
        assertEquals(0, l.failures());
        assertEquals(T0 + PinLockout.LOCK_MS, l.lockedUntil());
    }

    @Test
    public void unlocksAfterFifteenMinutesWithAFreshCount() {
        PinLockout l = new PinLockout(0, 0);
        for (int i = 0; i < PinLockout.MAX_FAILURES; i++) l.attempt(false, T0);
        assertEquals(15 * 60_000L, PinLockout.LOCK_MS);
        assertTrue(l.isLocked(T0 + PinLockout.LOCK_MS - 1));
        assertFalse(l.isLocked(T0 + PinLockout.LOCK_MS));
        assertEquals(PinLockout.Result.WRONG, l.attempt(false, T0 + PinLockout.LOCK_MS));
        assertEquals(PinLockout.MAX_FAILURES - 1, l.attemptsLeft());
    }

    @Test
    public void aCorrectPinResetsTheCount() {
        PinLockout l = new PinLockout(0, 0);
        for (int i = 0; i < PinLockout.MAX_FAILURES - 1; i++) l.attempt(false, T0);
        assertEquals(PinLockout.Result.OK, l.attempt(true, T0 + 1));
        assertEquals(0, l.failures());
        // Four more wrong ones are fine again: the earlier ones no longer count.
        for (int i = 0; i < PinLockout.MAX_FAILURES - 1; i++) assertEquals(PinLockout.Result.WRONG, l.attempt(false, T0 + 2));
    }

    @Test
    public void stateSurvivesBeingSavedAndRestored() {
        PinLockout l = new PinLockout(0, 0);
        l.attempt(false, T0);
        l.attempt(false, T0);
        PinLockout restored = new PinLockout(l.failures(), l.lockedUntil());
        for (int i = 0; i < 2; i++) assertEquals(PinLockout.Result.WRONG, restored.attempt(false, T0 + 1));
        assertEquals(PinLockout.Result.LOCKED, restored.attempt(false, T0 + 1));
        PinLockout locked = new PinLockout(restored.failures(), restored.lockedUntil());
        assertTrue(locked.isLocked(T0 + 60_000L));
    }

    @Test
    public void settingTheClockBackNeverLocksForLongerThanTheLockPeriod() {
        PinLockout l = new PinLockout(0, T0 + PinLockout.LOCK_MS);
        // The clock was set back by a day: the lock end looks a day and 15 minutes away.
        long now = T0 - 24 * 3600_000L;
        assertTrue(l.isLocked(now));
        assertEquals(PinLockout.LOCK_MS, l.remainingMs(now));
    }

    @Test
    public void damagedSavedValuesAreHarmless() {
        PinLockout l = new PinLockout(-3, 0);
        assertEquals(0, l.failures());
        assertFalse(l.isLocked(T0));
    }
}
