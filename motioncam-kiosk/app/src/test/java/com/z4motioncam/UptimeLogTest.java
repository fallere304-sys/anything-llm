package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class UptimeLogTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** Controllable clock: wall time and time since boot. */
    static final class FakeClock implements UptimeLog.Clock {
        long wall = 1_790_000_000_000L;
        long boot = 3_600_000L;

        public long wallMs() { return wall; }
        public long sinceBootMs() { return boot; }
        String id = "boot-1";
        public String bootId() { return id; }

        /** The phone was off for this long and has just come up again. */
        void reboot(int offMinutes) {
            wall += offMinutes * 60_000L;
            boot = 40_000L;
            id += "+";
        }

        void advanceMinutes(int m) {
            wall += m * 60_000L;
            boot += m * 60_000L;
        }
    }

    private static UptimeLog.Snapshot snap(int pct, float temp, String power) {
        UptimeLog.Snapshot s = new UptimeLog.Snapshot();
        s.batteryPct = pct;
        s.tempC = temp;
        s.voltageMv = 3700;
        s.power = power;
        s.health = "良好";
        s.thermal = "NORMAL";
        return s;
    }

    private static void run(UptimeLog log, FakeClock c, int minutes, UptimeLog.Snapshot s) {
        for (int i = 0; i < minutes; i++) {
            c.advanceMinutes(1);
            log.beat(s);
        }
    }

    @Test
    public void suddenPowerLossIsDetectedFromLastHeartbeat() {
        File dir = tmp.getRoot();
        FakeClock c = new FakeClock();
        UptimeLog log = new UptimeLog(dir, c);
        long start = c.wall;
        log.begin(snap(100, 30f, "満充電"));
        run(log, c, 185, snap(3, 44.5f, "接続中・充電停止")); // runs 3 h 05 min, then power dies
        long lastBeat = c.wall;

        // Phone is off for 4 hours, then boots: the since-boot counter restarts from ~0.
        c.reboot(4 * 60);
        UptimeLog after = new UptimeLog(dir, c);
        after.begin(snap(100, 28f, "満充電"));
        String j = after.json();
        assertTrue(j, j.contains("\"start\":" + start + ",\"end\":" + lastBeat + ",\"minutes\":185"));
        assertTrue(j, j.contains(UptimeLog.END_POWER_LOSS));
        // The state right before it died is kept: battery 3 %, 44.5 C, charging stopped.
        assertTrue(j, j.contains("\"last\":{\"battery\":3,\"tempC\":44.5,\"voltageMv\":3700,\"power\":\"接続中・充電停止\""));
    }

    @Test
    public void theLastDailyRestartIsKnownAndIsNotAFault() {
        File dir = tmp.getRoot();
        FakeClock c = new FakeClock();
        UptimeLog log = new UptimeLog(dir, c);
        log.begin(snap(80, 35f, "充電中"));
        assertEquals(0, log.lastDailyRestartMs());
        run(log, c, 20, snap(80, 35f, "充電中"));
        long restart = c.wall;
        log.end(UptimeLog.END_DAILY, snap(80, 35f, "充電中"));
        c.advanceMinutes(1);
        UptimeLog next = new UptimeLog(dir, c);
        next.begin(snap(80, 35f, "充電中"));
        assertEquals(restart, next.lastDailyRestartMs());
        assertFalse(next.json().contains(UptimeLog.END_APP_KILLED));
        // Still known after later stops of other kinds.
        run(next, c, 5, snap(80, 35f, "充電中"));
        next.end(UptimeLog.END_STOP, snap(80, 35f, "充電中"));
        UptimeLog later = new UptimeLog(dir, c);
        later.begin(snap(80, 35f, "充電中"));
        assertEquals(restart, later.lastDailyRestartMs());
        assertTrue(later.json().contains("\"lastDaily\":" + restart));
    }

    @Test
    public void appKilledWhilePhoneKeepsRunning() {
        File dir = tmp.getRoot();
        FakeClock c = new FakeClock();
        UptimeLog log = new UptimeLog(dir, c);
        log.begin(snap(80, 35f, "充電中"));
        run(log, c, 10, snap(80, 35f, "充電中"));
        c.advanceMinutes(2); // app restarted by Android two minutes later, no reboot
        UptimeLog again = new UptimeLog(dir, c);
        again.begin(snap(80, 35f, "充電中"));
        assertTrue(again.json().contains(UptimeLog.END_APP_KILLED));
        assertFalse(again.json().contains(UptimeLog.END_POWER_LOSS));
    }

    @Test
    public void cleanStopsAreRecordedOnce() {
        File dir = tmp.getRoot();
        FakeClock c = new FakeClock();
        UptimeLog log = new UptimeLog(dir, c);
        log.begin(snap(90, 33f, "充電中"));
        run(log, c, 30, snap(90, 33f, "充電中"));
        log.end(UptimeLog.END_SHUTDOWN, snap(90, 33f, "充電中"));
        log.end(UptimeLog.END_STOP, snap(90, 33f, "充電中")); // onDestroy after the shutdown notice
        c.reboot(1);
        UptimeLog next = new UptimeLog(dir, c);
        next.begin(snap(90, 30f, "充電中"));
        String j = next.json();
        assertTrue(j, j.contains(UptimeLog.END_SHUTDOWN));
        assertFalse("closed session is not reported again", j.contains(UptimeLog.END_POWER_LOSS));
        assertFalse(j.contains(UptimeLog.END_STOP));
        assertTrue(j.contains("\"minutes\":30"));
    }

    @Test
    public void samplesEveryFiveMinutesAndCountsUptime() {
        FakeClock c = new FakeClock();
        UptimeLog log = new UptimeLog(tmp.getRoot(), c);
        log.begin(snap(50, 36f, "充電中"));
        run(log, c, 23, snap(55, 36.5f, "充電中"));
        assertEquals(23, log.minutes());
        String j = log.json();
        int samples = j.split("\"t\":", -1).length - 1;
        assertEquals(4, samples); // at 5, 10, 15, 20 minutes
        assertTrue(j.startsWith("{\"current\":{\"start\":"));
        assertTrue(j.endsWith("]}"));
    }

    @Test
    public void eventsAreKeptAcrossRestartsNewestFirst() {
        File dir = tmp.getRoot();
        FakeClock c = new FakeClock();
        UptimeLog log = new UptimeLog(dir, c);
        log.begin(snap(80, 30f, "充電中"));
        long t1 = c.wall;
        log.event("画面が消えました");
        c.advanceMinutes(1);
        log.event("画面を点けてアプリを前面に戻しました\t（タブや改行は\n消す）");
        UptimeLog after = new UptimeLog(dir, c);
        after.begin(snap(80, 30f, "充電中"));
        String json = after.json();
        int second = json.indexOf("画面を点けて");
        int first = json.indexOf("画面が消えました");
        assertTrue(json, second > 0 && first > second); // newest first
        assertTrue(json, json.contains("\"t\":" + t1));
        assertFalse(json, json.contains("\\t"));
    }

    /** Runs a session, brings up the power menu, stays alive for {@code aliveSec} and then loses power. */
    private String cutAfterMenu(int aliveSec) throws Exception {
        File dir = tmp.newFolder();
        FakeClock c = new FakeClock();
        UptimeLog log = new UptimeLog(dir, c);
        log.begin(snap(80, 30f, "充電中"));
        run(log, c, 3, snap(80, 30f, "充電中"));
        log.powerMenuOpened(snap(80, 30f, "充電中"));
        for (int s = 5; s <= aliveSec; s += 5) {
            c.wall += 5_000L;
            c.boot += 5_000L;
            log.keepAlive(snap(80, 30f, "充電中"));
        }
        c.reboot(10);
        UptimeLog after = new UptimeLog(dir, c);
        after.begin(snap(80, 30f, "充電中"));
        assertEquals(10, after.previousStop().offMinutes);
        return after.previousStop().reason;
    }

    @Test
    public void powerGoneRightAfterThePowerMenuWasTheButton() throws Exception {
        assertEquals(EndReason.BUTTON_HELD, cutAfterMenu(0));
        assertEquals(EndReason.BUTTON_HELD, cutAfterMenu(25));
        // Still running long after the menu: whatever stopped it later was something else.
        assertEquals(UptimeLog.END_POWER_LOSS, cutAfterMenu(30));
    }

    @Test
    public void theBootIdTellsARestartEvenWhenTheCounterDoesNot() {
        FakeClock c = new FakeClock();
        c.boot = 30_000L;
        new UptimeLog(tmp.getRoot(), c).begin(snap(80, 30f, "充電中"));
        c.reboot(5);
        c.boot = 90_000L; // the app came up later after this boot than it did before
        UptimeLog after = new UptimeLog(tmp.getRoot(), c);
        after.begin(snap(80, 30f, "充電中"));
        assertEquals(UptimeLog.END_POWER_LOSS, after.previousStop().reason);
    }

    @Test
    public void plannedRestartsDoNotHideTheLastRealStop() {
        File dir = tmp.getRoot();
        FakeClock c = new FakeClock();
        UptimeLog log = new UptimeLog(dir, c);
        log.begin(snap(80, 30f, "充電中"));
        assertNull(log.previousStop());
        assertNull(log.lastUnplannedStop());
        c.advanceMinutes(5);
        long off = c.wall;
        log.end(EndReason.POWER_MENU, snap(80, 30f, "充電中"));
        c.reboot(125);
        UptimeLog second = new UptimeLog(dir, c);
        second.begin(snap(80, 30f, "充電中"));
        c.advanceMinutes(60);
        second.end(UptimeLog.END_DAILY, snap(80, 30f, "充電中"));
        c.advanceMinutes(1);
        UptimeLog third = new UptimeLog(dir, c);
        third.begin(snap(80, 30f, "充電中"));
        assertEquals(UptimeLog.END_DAILY, third.previousStop().reason);
        UptimeLog.Stop s = third.lastUnplannedStop();
        assertEquals(off, s.endMs);
        assertEquals(125, s.offMinutes);
        assertEquals("{\"at\":" + off + ",\"who\":\"はい（推定）\",\"cause\":\"電源メニュー\",\"off\":\"約2時間5分\"}",
                s.json());
        String j = third.json();
        assertTrue(j, j.contains("\"who\":\"はい（推定）\",\"cause\":\"電源メニュー\",\"off\":\"約2時間5分\",\"planned\":false"));
        assertTrue(j, j.contains("\"off\":\"約1分\",\"planned\":true"));
    }
}
