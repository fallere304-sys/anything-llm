package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;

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
