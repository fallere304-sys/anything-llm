package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;

import org.junit.After;
import org.junit.Test;

public class ServerClockTest {
    private static final long SERVER = 1_796_000_000_000L;
    private static final long HOUR = 3_600_000L;

    private static final class Fake implements ServerClock.Ticker {
        long wall = SERVER - 5_000;
        long elapsed = 50_000L;

        @Override
        public long wallMs() {
            return wall;
        }

        @Override
        public long elapsedMs() {
            return elapsed;
        }

        void pass(long ms) {
            wall += ms;
            elapsed += ms;
        }
    }

    /** What a clock that was told the time by a server keeps. */
    private static String savedAfterSync(Fake f, String boot) {
        ServerClock c = new ServerClock(f);
        c.restore(null, boot);
        c.set(SERVER, f.elapsed);
        return c.save();
    }

    private static ServerClock restarted(Fake f, String saved, String boot) {
        ServerClock c = new ServerClock(f);
        c.restore(saved, boot);
        return c;
    }

    @Test
    public void withNothingLearntItIsTheDeviceClockAndNothingIsSaved() {
        Fake f = new Fake();
        ServerClock c = restarted(f, null, "a");
        assertEquals(f.wall, c.now());
        assertFalse(c.trusted());
        assertNull(c.save());
    }

    @Test
    public void afterSyncChangingTheDeviceClockDoesNotMoveIt() {
        Fake f = new Fake();
        ServerClock c = new ServerClock(f);
        c.set(SERVER, f.elapsed);
        f.elapsed += 2_000;
        f.wall += 999_999_999L;
        assertEquals(SERVER + 2_000, c.now());
    }

    @Test
    public void restartWithinTheSameBootIsExactWhateverTheDeviceClockSays() {
        Fake f = new Fake();
        String saved = savedAfterSync(f, "a");
        f.pass(10_000);
        f.wall -= 7 * HOUR;
        ServerClock c = restarted(f, saved, "a");
        assertEquals(SERVER + 10_000, c.now());
        assertTrue(c.trusted());
    }

    @Test
    public void rebootWithoutNetworkCorrectsTheDeviceClockByTheSavedDifference() {
        Fake f = new Fake();
        String saved = savedAfterSync(f, "a");
        f.wall += 2 * HOUR; // switched off for two hours
        f.elapsed = 30_000;
        ServerClock c = restarted(f, saved, "b");
        assertEquals(SERVER + 2 * HOUR, c.now());
        assertFalse(c.trusted());
        f.wall -= HOUR; // and a later change of the device clock does not move it
        f.elapsed += 1_000;
        assertEquals(SERVER + 2 * HOUR + 1_000, c.now());
    }

    @Test
    public void aResetDeviceClockNeverGoesBackBehindWhatWasSeen() {
        Fake f = new Fake();
        String saved = savedAfterSync(f, "a");
        f.wall = 30_000; // empty battery: 1970
        f.elapsed = 30_000;
        ServerClock c = restarted(f, saved, "b");
        assertEquals(SERVER + 30_000, c.now());
        // The system gets the time right later: taken over.
        f.wall = SERVER + 5 * HOUR - 5_000;
        assertEquals(SERVER + 5 * HOUR, c.now());
    }

    @Test
    public void estimatesDoNotReplaceWhatAServerSaid() {
        Fake f = new Fake();
        String saved = savedAfterSync(f, "a");
        f.wall = SERVER + 1000 * HOUR; // wrong, far ahead, at the next start without network
        f.elapsed = 30_000;
        ServerClock c = restarted(f, saved, "b");
        f.elapsed += 60_000;
        String again = c.save();
        // The device clock is right again at the start after that.
        f.wall = SERVER + HOUR - 5_000;
        f.elapsed = 20_000;
        assertEquals(SERVER + HOUR, restarted(f, again, "c").now());
    }

    @Test
    public void damagedSavedValuesAreIgnored() {
        Fake f = new Fake();
        for (String s : new String[] {"", "x;y;z;1;a", "1;2", "5;0;0;1;a"}) {
            assertEquals(f.wall, restarted(f, s, "a").now());
        }
    }

    @Test
    public void statusTellsWhetherAServerConfirmedTheTime() {
        Fake f = new Fake();
        ServerClock c = new ServerClock(f);
        c.restore(null, "a");
        assertEquals("{\"synced\":false,\"at\":0}", c.statusJson()); // a kept difference is not a confirmation
        assertTrue(c.statusLine().contains("未確認"));
        c.set(SERVER, f.elapsed);
        assertEquals("{\"synced\":true,\"at\":" + SERVER + "}", c.statusJson());
        assertFalse(c.statusLine().contains("未確認"));
    }

    /** An answer is kept as "server time at monotonic 0"; the status must still say when it came. */
    @Test
    public void statusTellsWhenTheAnswerCameNotWhenThePhoneStarted() {
        Fake f = new Fake();
        f.elapsed = 100 * HOUR;
        ServerClock c = new ServerClock(f);
        c.set(SERVER - f.elapsed, 0);
        assertEquals(SERVER, c.syncedAtMs());
    }

    @Test
    public void retriesBackOffUpToAnHourAndAnAnswerWaitsSixHours() {
        assertEquals(6 * 3600_000L, ServerClock.nextSyncDelayMs(0));
        assertEquals(60_000L, ServerClock.nextSyncDelayMs(1));
        assertEquals(120_000L, ServerClock.nextSyncDelayMs(2));
        assertEquals(3600_000L, ServerClock.nextSyncDelayMs(7));
        assertEquals(3600_000L, ServerClock.nextSyncDelayMs(10_000));
    }

    @Test
    public void writesJapanTimeWhateverTheDeviceZoneIs() {
        TimeZone saved = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
        try {
            // 2026-09-28 18:12:45 UTC
            assertEquals("2026/09/29 03:12:45", ServerClock.format("yyyy/MM/dd HH:mm:ss", 1790619165000L));
        } finally {
            TimeZone.setDefault(saved);
        }
    }

    @Test
    public void zipEntriesReadAsJapanTimeInAnyDeviceZone() {
        long t = 1790619165000L;
        TimeZone ny = TimeZone.getTimeZone("America/New_York");
        long given = ServerClock.zipEntryTime(t, ny);
        assertEquals(t + ServerClock.JST.getOffset(t), given + ny.getOffset(t));
        assertEquals(t, ServerClock.zipEntryTime(t, ServerClock.JST));
    }

    // ---- NTP ----

    private final List<DatagramSocket> sockets = new ArrayList<>();

    @After
    public void close() {
        for (DatagramSocket s : sockets) s.close();
    }

    private DatagramSocket socket(String address, int port) throws IOException {
        DatagramSocket s = new DatagramSocket(port, InetAddress.getByName(address));
        sockets.add(s);
        return s;
    }

    /** Servers on 127.0.0.1, .2, ... on one port; null = never answers. {@code echo} false = forged. */
    private int serve(boolean echo, Long... times) throws IOException {
        int port = 0;
        for (int n = 0; n < times.length; n++) {
            final DatagramSocket server = socket("127.0.0." + (n + 1), port);
            port = server.getLocalPort();
            final Long time = times[n];
            if (time == null) continue;
            final boolean copy = echo;
            new Thread() {
                @Override
                public void run() {
                    try {
                        byte[] q = new byte[48];
                        DatagramPacket p = new DatagramPacket(q, q.length);
                        server.receive(p);
                        byte[] b = new byte[48];
                        b[0] = 0x24; // version 4, server
                        b[1] = 1;
                        if (copy) System.arraycopy(q, 40, b, 24, 8);
                        long seconds = time / 1000 + 2_208_988_800L;
                        for (int at : new int[] {32, 40}) {
                            for (int i = 0; i < 4; i++) b[at + i] = (byte) (seconds >>> (24 - 8 * i));
                        }
                        server.send(new DatagramPacket(b, b.length, p.getSocketAddress()));
                    } catch (IOException ignored) {
                        // the assertion fails
                    }
                }
            }.start();
        }
        return port;
    }

    private static final String[] TWO = {"127.0.0.1", "127.0.0.2"};

    @Test
    public void asksAnNtpServer() throws Exception {
        ServerClock c = new ServerClock(new Fake());
        assertTrue(c.sync(TWO, serve(true, SERVER, null), 500));
        assertEquals(SERVER, c.now());
        assertTrue(c.trusted());
    }

    @Test
    public void noAnswerLeavesTheClockAsItWas() throws Exception {
        Fake f = new Fake();
        ServerClock c = new ServerClock(f);
        assertFalse(c.sync(TWO, serve(true, null, null), 200));
        assertEquals(f.wall, c.now());
        assertFalse(c.synced());
    }

    @Test
    public void anAnswerWithoutOurNumberOrFromThePastIsRefused() throws Exception {
        Fake f = new Fake();
        ServerClock c = new ServerClock(f);
        assertFalse(c.sync(new String[] {"127.0.0.1"}, serve(false, SERVER), 500));
        close();
        assertFalse(c.sync(new String[] {"127.0.0.1"}, serve(true, 1_600_000_000_000L), 500));
        assertEquals(f.wall, c.now());
    }

    @Test
    public void aDeviceClockFarOffIsCorrectedWhenTwoServersAgree() throws Exception {
        Fake f = new Fake();
        f.wall = SERVER - 100 * HOUR;
        ServerClock c = new ServerClock(f);
        assertTrue(c.sync(TWO, serve(true, SERVER, SERVER), 500));
        assertEquals(SERVER, c.now());
    }

    @Test
    public void twoServersThatDisagreeWithEachOtherAndTheEstimateAreNotBelieved() throws Exception {
        Fake f = new Fake();
        ServerClock c = new ServerClock(f);
        assertFalse(c.sync(TWO, serve(true, SERVER + 100 * HOUR, SERVER + 200 * HOUR), 500));
        assertEquals(f.wall, c.now());
    }

    @Test
    public void aWildAnswerDoesNotOutweighTheOtherServer() throws Exception {
        ServerClock c = new ServerClock(new Fake());
        assertTrue(c.sync(TWO, serve(true, SERVER + 100 * HOUR, SERVER), 500));
        assertEquals(SERVER, c.now());
    }

    @Test
    public void oneServerAloneCannotMoveATrustedTimeFar() throws Exception {
        Fake f = new Fake();
        ServerClock c = new ServerClock(f);
        c.set(SERVER, f.elapsed);
        assertFalse(c.sync(TWO, serve(true, SERVER - 100 * HOUR, null), 300));
        assertEquals(SERVER, c.now());
        close();
        assertTrue(c.sync(TWO, serve(true, SERVER - 100 * HOUR, SERVER - 100 * HOUR), 500));
        assertEquals(SERVER - 100 * HOUR, c.now());
    }
}
