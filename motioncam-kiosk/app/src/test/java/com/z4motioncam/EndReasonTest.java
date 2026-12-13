package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class EndReasonTest {
    private static UptimeLog.Snapshot snap(int pct, float tempC, String power) {
        UptimeLog.Snapshot s = new UptimeLog.Snapshot();
        s.batteryPct = pct;
        s.tempC = tempC;
        s.power = power;
        return s;
    }

    @Test
    public void thePowerMenuJustBeforeMeansAPersonDidIt() {
        assertEquals(EndReason.POWER_MENU, EndReason.onShutdownNotice(snap(80, 30, "充電中"), 0));
        assertEquals(EndReason.POWER_MENU, EndReason.onShutdownNotice(snap(1, 30, "未接続"), EndReason.MENU_MS));
        assertEquals(EndReason.SHUTDOWN_OTHER,
                EndReason.onShutdownNotice(snap(80, 30, "充電中"), EndReason.MENU_MS + 1));
        assertEquals(EndReason.SHUTDOWN_OTHER, EndReason.onShutdownNotice(snap(80, 30, "充電中"), -1));
    }

    @Test
    public void anEmptyBatteryOrHeatExplainTheRest() {
        assertEquals(EndReason.SHUTDOWN_BATTERY, EndReason.onShutdownNotice(snap(2, 30, "未接続"), -1));
        assertEquals(EndReason.SHUTDOWN_HEAT, EndReason.onShutdownNotice(snap(60, 57, "充電中"), -1));
        assertEquals(EndReason.LOSS_BATTERY, EndReason.afterSilentStop(snap(3, 30, "未接続"), false));
        assertEquals(EndReason.LOSS_HEAT, EndReason.afterSilentStop(snap(60, 57, "充電中"), false));
        assertEquals(UptimeLog.END_POWER_LOSS, EndReason.afterSilentStop(snap(2, 30, "充電中"), false));
        assertEquals(UptimeLog.END_POWER_LOSS, EndReason.afterSilentStop(snap(-1, Float.NaN, ""), false));
    }

    @Test
    public void offAndRestartAreToldApart() {
        UptimeLog.Snapshot fine = snap(80, 30, "充電中");
        assertEquals(EndReason.MENU_OFF, EndReason.onShutdownNotice(fine, 0, "0"));
        assertEquals(EndReason.MENU_REBOOT, EndReason.onShutdownNotice(fine, 0, "1"));
        assertEquals(EndReason.OTHER_REBOOT, EndReason.onShutdownNotice(snap(1, 30, "未接続"), -1, "1,reason"));
        assertEquals(EndReason.SHUTDOWN_BATTERY, EndReason.onShutdownNotice(snap(1, 30, "未接続"), -1, "0"));
        assertEquals(EndReason.WHO_YES, EndReason.who(EndReason.MENU_REBOOT));
        assertEquals(EndReason.WHO_UNKNOWN, EndReason.who(EndReason.OTHER_REBOOT));
    }

    @Test
    public void aScreenComingOnIsOnlyAClue() {
        UptimeLog.Snapshot fine = snap(80, 30, "充電中");
        assertEquals(EndReason.LOSS_AFTER_SCREEN_ON, EndReason.afterSilentStop(fine, false, true));
        assertEquals(EndReason.BUTTON_HELD, EndReason.afterSilentStop(fine, true, true));
        assertEquals(EndReason.LOSS_BATTERY, EndReason.afterSilentStop(snap(1, 30, "未接続"), false, true));
        assertEquals(EndReason.WHO_UNKNOWN, EndReason.who(EndReason.LOSS_AFTER_SCREEN_ON));
    }

    @Test
    public void theAppAloneStopped() {
        assertEquals(EndReason.APP_UPDATED, EndReason.appStopped(true, true));
        assertEquals(EndReason.APP_CRASHED, EndReason.appStopped(false, true));
        assertEquals(UptimeLog.END_APP_KILLED, EndReason.appStopped(false, false));
    }

    @Test
    public void theShortAnswerNeverClaimsMoreThanWasSeen() {
        assertEquals(EndReason.BUTTON_HELD, EndReason.afterSilentStop(snap(1, 30, "未接続"), true));
        assertEquals(EndReason.WHO_YES, EndReason.who(EndReason.POWER_MENU));
        assertEquals(EndReason.WHO_YES, EndReason.who(EndReason.BUTTON_HELD));
        assertEquals(EndReason.WHO_NO, EndReason.who(EndReason.LOSS_BATTERY));
        assertEquals(EndReason.WHO_NO, EndReason.who(EndReason.SHUTDOWN_HEAT));
        assertEquals(EndReason.WHO_UNKNOWN, EndReason.who(UptimeLog.END_POWER_LOSS));
        assertEquals(EndReason.WHO_UNKNOWN, EndReason.who(EndReason.SHUTDOWN_OTHER));
        assertEquals(EndReason.WHO_UNKNOWN, EndReason.who(UptimeLog.END_SHUTDOWN)); // older records
        assertEquals(EndReason.WHO_AUTO, EndReason.who(UptimeLog.END_DAILY));
        assertEquals(EndReason.WHO_APP, EndReason.who(EndReason.APP_CRASHED));
    }

    @Test
    public void mailOnlyForStopsWorthKnowing() {
        assertTrue(EndReason.needsMail(EndReason.POWER_MENU, 0));
        assertTrue(EndReason.needsMail(UptimeLog.END_POWER_LOSS, -1));
        assertTrue(EndReason.needsMail(EndReason.LOSS_BATTERY, 30));
        assertFalse(EndReason.needsMail(UptimeLog.END_DAILY, 30));
        assertFalse(EndReason.needsMail(EndReason.APP_UPDATED, 30));
        assertFalse(EndReason.needsMail(EndReason.APP_CRASHED, 1));
        assertTrue(EndReason.needsMail(EndReason.APP_CRASHED, EndReason.APP_MAIL_MINUTES));
    }

    @Test
    public void howLongItWasOff() {
        assertEquals("不明", EndReason.offText(-1));
        assertEquals("1分未満", EndReason.offText(0));
        assertEquals("約59分", EndReason.offText(59));
        assertEquals("約2時間0分", EndReason.offText(120));
        assertEquals("約2日3時間", EndReason.offText(2 * 24 * 60 + 185));
    }
}
