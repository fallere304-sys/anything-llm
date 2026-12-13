package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.TimeZone;

import org.junit.Test;

public class ServerClockTest {
    private static final long SERVER = 1_796_000_000_000L;

    private static final class Fake implements ServerClock.Ticker {
        long wall = 1_000_000L;
        long elapsed = 50_000L;

        @Override
        public long wallMs() {
            return wall;
        }

        @Override
        public long elapsedMs() {
            return elapsed;
        }
    }

    @Test
    public void beforeSyncTheSavedDifferenceCorrectsTheDeviceClock() {
        Fake f = new Fake();
        ServerClock c = new ServerClock(f);
        assertFalse(c.synced());
        assertEquals(f.wall, c.now());
        c.restore(5_000);
        assertEquals(f.wall + 5_000, c.now());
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
    public void statusTellsWhetherAServerConfirmedTheTime() {
        Fake f = new Fake();
        ServerClock c = new ServerClock(f);
        c.restore(5_000);
        assertEquals("{\"synced\":false,\"at\":0}", c.statusJson()); // a kept difference is not a confirmation
        assertTrue(c.statusLine().contains("未確認"));
        c.set(SERVER, f.elapsed);
        assertEquals("{\"synced\":true,\"at\":" + SERVER + "}", c.statusJson());
        assertFalse(c.statusLine().contains("未確認"));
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

    @Test
    public void asksAnNtpServer() throws Exception {
        final DatagramSocket server = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread() {
            @Override
            public void run() {
                try {
                    byte[] b = new byte[48];
                    DatagramPacket p = new DatagramPacket(b, b.length);
                    server.receive(p);
                    b[0] = 0x1C; // server
                    b[1] = 1;
                    long seconds = SERVER / 1000 + 2_208_988_800L;
                    for (int at : new int[] {32, 40}) {
                        for (int i = 0; i < 4; i++) b[at + i] = (byte) (seconds >>> (24 - 8 * i));
                    }
                    server.send(new DatagramPacket(b, b.length, p.getSocketAddress()));
                } catch (IOException ignored) {
                    // the assertion below fails
                }
            }
        };
        t.start();
        try {
            ServerClock c = new ServerClock(new Fake());
            assertTrue(c.sync(new String[] {"127.0.0.1"}, server.getLocalPort(), 5_000));
            assertEquals(SERVER, c.now());
        } finally {
            server.close();
        }
    }

    @Test
    public void noAnswerLeavesTheClockAsItWas() throws Exception {
        DatagramSocket silent = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        try {
            Fake f = new Fake();
            ServerClock c = new ServerClock(f);
            assertFalse(c.sync(new String[] {"127.0.0.1"}, silent.getLocalPort(), 200));
            assertEquals(f.wall, c.now());
        } finally {
            silent.close();
        }
    }
}
