package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class NotifyTest {
    @Test
    public void onlyAppsScriptWebAppsAreAccepted() {
        assertTrue(Notifier.validUrl("https://script.google.com/macros/s/AKfy_cb-12/exec"));
        assertTrue(Notifier.validUrl("https://script.google.com/a/macros/example.com/s/AKfy/exec"));
        assertFalse(Notifier.validUrl("http://script.google.com/macros/s/AKfy/exec"));
        assertFalse(Notifier.validUrl("https://script.google.com.evil.example/macros/s/AKfy/exec"));
        assertFalse(Notifier.validUrl("https://example.com/macros/s/AKfy/exec"));
        assertFalse(Notifier.validUrl("https://script.google.com/macros/s/AKfy/dev"));
        assertFalse(Notifier.validUrl(""));
    }

    @Test
    public void theFormIsEncoded() {
        assertEquals("secret=a%26b&subject=%E9%9B%BB&body=1+2", Notifier.form("a&b", "電", "1 2"));
    }

    @Test
    public void oneMailOfAKindPerHour() {
        Alerts a = new Alerts();
        assertTrue(a.allow("drain", 0));
        assertFalse(a.allow("drain", Alerts.REPEAT_MS - 1));
        assertTrue(a.allow("stopped", 1));
        assertTrue(a.allow("drain", Alerts.REPEAT_MS));
    }

    @Test
    public void aReportedLowBatteryStaysReportedOverTheDailyRestart() {
        Alerts before = new Alerts();
        assertNotNull(before.lowBattery(25));
        Alerts after = new Alerts();
        after.restoreLowReported(before.lowReported());
        assertNull(after.lowBattery(24));
        assertNull(after.lowBattery(Alerts.RECOVERED_PCT));
        assertNotNull(after.lowBattery(29));
    }

    @Test
    public void lowBatteryOnceUntilRecovered() {
        Alerts a = new Alerts();
        assertNull(a.lowBattery(31));
        assertNotNull(a.lowBattery(30));
        assertNull(a.lowBattery(20));
        assertNull(a.lowBattery(39));
        assertNull(a.lowBattery(25));
        assertNull(a.lowBattery(40));
        assertNotNull(a.lowBattery(29));
        assertNull(a.lowBattery(-1));
    }
}
