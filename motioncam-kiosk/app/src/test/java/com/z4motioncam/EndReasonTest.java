package com.z4motioncam;

import static org.junit.Assert.assertEquals;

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
        assertEquals(EndReason.LOSS_BATTERY, EndReason.afterSilentStop(snap(3, 30, "未接続")));
        assertEquals(EndReason.LOSS_HEAT, EndReason.afterSilentStop(snap(60, 57, "充電中")));
        assertEquals(UptimeLog.END_POWER_LOSS, EndReason.afterSilentStop(snap(2, 30, "充電中")));
        assertEquals(UptimeLog.END_POWER_LOSS, EndReason.afterSilentStop(snap(-1, Float.NaN, "")));
    }

    @Test
    public void theAppAloneStopped() {
        assertEquals(EndReason.APP_UPDATED, EndReason.appStopped(true, true));
        assertEquals(EndReason.APP_CRASHED, EndReason.appStopped(false, true));
        assertEquals(UptimeLog.END_APP_KILLED, EndReason.appStopped(false, false));
    }
}
