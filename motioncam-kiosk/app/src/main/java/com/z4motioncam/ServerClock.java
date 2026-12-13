package com.z4motioncam;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.TimeZone;

/**
 * The time used on recordings: an NTP server's, not the device's (which may be wrong). The device
 * clock is never changed; only the difference is remembered and counted on the monotonic clock, so a
 * later change of the device clock does not move it. Recordings are written in Japan time.
 */
final class ServerClock {
    static final TimeZone JST = TimeZone.getTimeZone("Asia/Tokyo");
    static final String[] SERVERS = {"ntp.nict.jp", "time.google.com"};
    private static final long NTP_TO_UNIX_S = 2_208_988_800L;
    private static final long SANE_MS = 1_700_000_000_000L; // late 2023: anything earlier is no time

    /** The two clocks of the device. */
    interface Ticker {
        long wallMs();

        long elapsedMs();
    }

    private final Ticker ticker;
    private volatile boolean synced;
    private volatile long baseMs; // server time = elapsed + baseMs
    private volatile long savedDeltaMs; // server - device clock, from before the last restart

    ServerClock(Ticker ticker) {
        this.ticker = ticker;
    }

    /** The one used by the app. */
    static final ServerClock APP = new ServerClock(new Ticker() {
        @Override
        public long wallMs() {
            return System.currentTimeMillis();
        }

        @Override
        public long elapsedMs() {
            return android.os.SystemClock.elapsedRealtime();
        }
    });

    /** Before the first answer: the device clock corrected by what was learnt last time. */
    long now() {
        return synced ? ticker.elapsedMs() + baseMs : ticker.wallMs() + savedDeltaMs;
    }

    boolean synced() {
        return synced;
    }

    /** Server minus device clock, to be kept across restarts. */
    long deltaMs() {
        return now() - ticker.wallMs();
    }

    void restore(long deltaMs) {
        savedDeltaMs = deltaMs;
    }

    /** {@code serverMs} was the server's time when the monotonic clock showed {@code atElapsedMs}. */
    void set(long serverMs, long atElapsedMs) {
        baseMs = serverMs - atElapsedMs;
        synced = true;
    }

    /** Asks the servers in turn (network: not on the main thread). */
    boolean sync(String[] servers, int port, int timeoutMs) {
        for (String host : servers) {
            try {
                query(host, port, timeoutMs);
                return true;
            } catch (IOException | RuntimeException e) {
                // the next server
            }
        }
        return false;
    }

    private void query(String host, int port, int timeoutMs) throws IOException {
        DatagramSocket socket = new DatagramSocket();
        try {
            socket.setSoTimeout(timeoutMs);
            byte[] data = new byte[48];
            data[0] = 0x1B; // version 3, client
            long sent = ticker.elapsedMs();
            socket.send(new DatagramPacket(data, data.length, InetAddress.getByName(host), port));
            DatagramPacket answer = new DatagramPacket(data, data.length);
            socket.receive(answer);
            long received = ticker.elapsedMs();
            long serverReceived = timestampMs(data, 32);
            long serverSent = timestampMs(data, 40);
            int stratum = data[1] & 0xff;
            if (answer.getLength() < 48 || (data[0] & 7) != 4 || stratum < 1 || stratum > 15 || serverSent < SANE_MS) {
                throw new IOException("not a usable NTP answer");
            }
            long travel = Math.max(0, (received - sent) - (serverSent - serverReceived));
            set(serverSent + travel / 2, received);
        } finally {
            socket.close();
        }
    }

    static long timestampMs(byte[] b, int at) {
        long seconds = 0;
        long fraction = 0;
        for (int i = 0; i < 4; i++) {
            seconds = seconds << 8 | (b[at + i] & 0xff);
            fraction = fraction << 8 | (b[at + 4 + i] & 0xff);
        }
        if (seconds == 0) return 0;
        if (seconds < 0x80000000L) seconds += 0x100000000L; // NTP era 1 starts in 2036
        return (seconds - NTP_TO_UNIX_S) * 1000 + (fraction * 1000 >>> 32);
    }
}
