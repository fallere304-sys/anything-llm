package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SimpleKioskTest {
    private static final long T0 = 1_000_000_000_000L;

    @Test
    public void readyOnlyWhenPinningIsOnAndThisAppIsHome() {
        assertEquals(SimpleKiosk.Readiness.READY, SimpleKiosk.readiness(true, true));
        assertEquals(SimpleKiosk.Readiness.NEED_HOME, SimpleKiosk.readiness(true, false));
        assertEquals(SimpleKiosk.Readiness.NEED_PINNING_SETTING, SimpleKiosk.readiness(false, true));
        assertEquals(SimpleKiosk.Readiness.NEED_BOTH, SimpleKiosk.readiness(false, false));
    }

    @Test
    public void anUnreadablePinningSwitchIsNotHeldAgainstTheUser() {
        // Unknown counts as on: let the system answer the request instead of blocking.
        assertEquals(SimpleKiosk.Readiness.READY, SimpleKiosk.readiness(null, true));
        assertEquals(SimpleKiosk.Readiness.NEED_HOME, SimpleKiosk.readiness(null, false));
    }

    @Test
    public void firstRequestIsAllowedAndThenItWaitsHalfAnHour() {
        assertTrue(SimpleKiosk.shouldPrompt(T0, 0, false, false));
        assertEquals(30 * 60_000L, SimpleKiosk.REPROMPT_MS);
        assertFalse(SimpleKiosk.shouldPrompt(T0 + 1_000, T0, false, false));
        assertFalse(SimpleKiosk.shouldPrompt(T0 + SimpleKiosk.REPROMPT_MS - 1, T0, false, false));
        assertTrue(SimpleKiosk.shouldPrompt(T0 + SimpleKiosk.REPROMPT_MS, T0, false, false));
    }

    @Test
    public void neverAsksWhilePinnedOrReleased() {
        assertFalse(SimpleKiosk.shouldPrompt(T0, 0, true, false));
        assertFalse(SimpleKiosk.shouldPrompt(T0, 0, false, true));
        assertFalse(SimpleKiosk.shouldPrompt(T0 + SimpleKiosk.REPROMPT_MS * 5, T0, true, true));
    }

    @Test
    public void aClockSetBackDoesNotSilenceTheRequest() {
        assertTrue(SimpleKiosk.shouldPrompt(T0 - 24 * 3600_000L, T0, false, false));
    }

    @Test
    public void exitHintDependsOnTheAndroidVersion() {
        assertTrue(SimpleKiosk.exitHint(22).contains("履歴"));
        assertTrue(SimpleKiosk.exitHint(34).contains("長押し"));
        assertFalse(SimpleKiosk.exitHint(22).isEmpty());
    }
}
