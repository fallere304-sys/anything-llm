package com.z4motioncam;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The time used on recordings: an NTP server's, not the device's (which may be wrong). The device
 * clock is never changed; the time is counted on the monotonic clock, so a later change of the device
 * clock does not move it. Recordings are written in Japan time.
 *
 * <p>What is kept across restarts ({@link #save}): the latest time known to have passed (the time
 * cannot be before it), server minus device clock, and the monotonic clock with the boot it belongs
 * to. Within one boot that gives the exact time again; after a reboot without network it gives an
 * estimate that never goes back behind what was already seen (an empty battery resets the device
 * clock).
 */
final class ServerClock {
    static final TimeZone JST = TimeZone.getTimeZone("Asia/Tokyo");
    static final String[] SERVERS = {"ntp.nict.jp", "time.google.com"};
    private static final long NTP_TO_UNIX_S = 2_208_988_800L;
    static final long MIN_MS = 1_767_225_600_000L; // 2026: an earlier answer is not the time
    static final long MAX_MS = 4_102_444_800_000L; // 2100
    /** A larger difference from the time already counted needs a second server to say the same. */
    static final long DOUBT_MS = 60_000L;
    private static final long AGREE_MS = 5_000L;
    private static final long MAX_ROUND_TRIP_MS = 3_000L;
    static final long RESYNC_MS = 6 * 60 * 60_000L;
    private static final long RETRY_MIN_MS = 60_000L;
    private static final long RETRY_MAX_MS = 60 * 60_000L;

    /** The two clocks of the device. */
    interface Ticker {
        long wallMs();

        long elapsedMs();
    }

    private final Ticker ticker;
    private final AtomicBoolean syncing = new AtomicBoolean();
    private final Random random = new Random();

    // All guarded by "this".
    private boolean counting; // time = elapsed + baseMs
    private long baseMs;
    private boolean synced; // a server answered in this process
    private boolean trusted; // counted from a server's answer during this boot
    private boolean followDevice; // the device clock was behind what is known: take it once it is past
    private String bootId = "";
    private boolean known; // deltaMs and floorMs hold something
    private long deltaMs; // server - device clock, when last trusted
    private long floorMs; // the time was at least this when the monotonic clock showed floorAtMs
    private long floorAtMs;
    private long syncedAtMs; // server time of the last answer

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

    /** With nothing learnt ever, this is the device clock. */
    synchronized long now() {
        if (!counting) return ticker.wallMs();
        long t = ticker.elapsedMs() + baseMs;
        if (followDevice) t = Math.max(t, ticker.wallMs() + deltaMs);
        return t;
    }

    synchronized boolean synced() {
        return synced;
    }

    /** False while the time is only an estimate (no server answer since the phone was started). */
    synchronized boolean trusted() {
        return trusted;
    }

    /** Server time of the last answer since the app started; 0 when there was none. */
    synchronized long syncedAtMs() {
        return syncedAtMs;
    }

    /** For the status JSON read by the web pages. */
    synchronized String statusJson() {
        return "{\"synced\":" + trusted + ",\"at\":" + syncedAtMs + "}";
    }

    /** One line for the device's own screen. */
    synchronized String statusLine() {
        return trusted ? "時刻: サーバー時刻に合わせ済み（日本時間）"
                : "時刻: 未確認（端末の時計をもとにした日本時間。録画の時刻に「?」が付きます）";
    }

    /**
     * When to ask again: 6 hours after an answer; after failures 1, 2, 4 ... minutes up to 1 hour, so a
     * device without internet does not keep waking the radio. (A network change asks at once.)
     */
    static long nextSyncDelayMs(int failures) {
        if (failures <= 0) return RESYNC_MS;
        return Math.min(RETRY_MAX_MS, RETRY_MIN_MS << Math.min(failures - 1, 6));
    }

    /** {@code wallMs} written in Japan time. */
    static String format(String pattern, long wallMs) {
        SimpleDateFormat f = new SimpleDateFormat(pattern, Locale.US);
        f.setTimeZone(JST);
        return f.format(new Date(wallMs));
    }

    /**
     * ZIP entries store a clock reading without a zone, converted with the device's zone. This is the
     * value to give the entry so that the stored reading is the Japan time of {@code wallMs}.
     */
    static long zipEntryTime(long wallMs, TimeZone device) {
        return wallMs + JST.getOffset(wallMs) - device.getOffset(wallMs);
    }

    /** What to keep for the next start, or null when no server ever answered. */
    synchronized String save() {
        long elapsed = ticker.elapsedMs();
        long floor;
        long delta;
        if (trusted) {
            floor = now();
            delta = floor - ticker.wallMs();
        } else if (known) {
            // An estimate must not replace what was learnt; only the certain lower bound moves on.
            floor = floorMs + (elapsed - floorAtMs);
            delta = deltaMs;
        } else {
            return null;
        }
        return floor + ";" + delta + ";" + elapsed + ";" + (trusted ? 1 : 0) + ";" + bootId;
    }

    /**
     * Takes over what {@link #save} gave before the last restart.
     *
     * @param saved may be null or damaged (then the device clock is used)
     * @param boot an id that changes with every start of the phone, "" when unknown
     */
    synchronized void restore(String saved, String boot) {
        bootId = boot == null ? "" : boot;
        if (trusted || saved == null) return;
        String[] f = saved.split(";", -1);
        if (f.length != 5) return;
        long floor;
        long delta;
        long at;
        try {
            floor = Long.parseLong(f[0]);
            delta = Long.parseLong(f[1]);
            at = Long.parseLong(f[2]);
        } catch (NumberFormatException e) {
            return;
        }
        if (floor < MIN_MS || floor > MAX_MS) return;
        long elapsed = ticker.elapsedMs();
        boolean sameBoot = !bootId.isEmpty() && bootId.equals(f[4]) && elapsed >= at;
        // Least possible time now: the saved one plus what certainly passed since.
        long least = floor;
        if (sameBoot) least += elapsed - at;
        else if (!bootId.isEmpty() && !f[4].isEmpty() && !bootId.equals(f[4])) least += elapsed;
        long byDevice = ticker.wallMs() + delta;
        trusted = sameBoot && f[3].equals("1");
        followDevice = !trusted && byDevice < least;
        baseMs = (trusted ? least : Math.max(byDevice, least)) - elapsed;
        deltaMs = delta;
        floorMs = least;
        floorAtMs = elapsed;
        known = true;
        counting = true;
    }

    /** {@code serverMs} was the server's time when the monotonic clock showed {@code atElapsedMs}. */
    synchronized void set(long serverMs, long atElapsedMs) {
        baseMs = serverMs - atElapsedMs;
        syncedAtMs = ticker.elapsedMs() + baseMs; // not serverMs: that one belongs to atElapsedMs
        counting = true;
        synced = true;
        trusted = true;
        followDevice = false;
    }

    /**
     * Asks the servers (network: not on the main thread). A second call while one runs does nothing.
     *
     * @return true when the time was set from an answer
     */
    boolean sync(String[] servers, int port, int timeoutMs) {
        if (!syncing.compareAndSet(false, true)) return false;
        try {
            List<Long> bases = new ArrayList<>(); // server time minus monotonic clock, per answer
            for (String host : servers) {
                long base;
                try {
                    base = query(host, port, timeoutMs);
                } catch (IOException | RuntimeException e) {
                    continue; // the next server
                }
                for (long other : bases) {
                    if (Math.abs(other - base) <= AGREE_MS) return accept(base);
                }
                if (bases.isEmpty() && near(base)) return accept(base);
                bases.add(base);
            }
            // No two agree. A lone far-off answer only replaces an estimate, never a server's time.
            for (long base : bases) {
                if (near(base)) return accept(base);
            }
            return bases.size() == 1 && !trusted() && accept(bases.get(0));
        } finally {
            syncing.set(false);
        }
    }

    private synchronized boolean near(long base) {
        return Math.abs(ticker.elapsedMs() + base - now()) <= DOUBT_MS;
    }

    private synchronized boolean accept(long base) {
        set(base, 0);
        return true;
    }

    /** @return the server's time minus the monotonic clock */
    private long query(String host, int port, int timeoutMs) throws IOException {
        DatagramSocket socket = new DatagramSocket();
        try {
            socket.setSoTimeout(timeoutMs);
            socket.connect(InetAddress.getByName(host), port); // answers from elsewhere are dropped
            byte[] request = new byte[48];
            request[0] = 0x23; // version 4, client
            byte[] nonce = new byte[8]; // the server must send it back: a blind forger cannot
            random.nextBytes(nonce);
            System.arraycopy(nonce, 0, request, 40, 8);
            long sent = ticker.elapsedMs();
            socket.send(new DatagramPacket(request, request.length));
            byte[] data = new byte[48];
            DatagramPacket answer = new DatagramPacket(data, data.length);
            socket.receive(answer);
            long received = ticker.elapsedMs();
            for (int i = 0; i < 8; i++) {
                if (data[24 + i] != nonce[i]) throw new IOException("not the answer to this question");
            }
            long serverReceived = timestampMs(data, 32);
            long serverSent = timestampMs(data, 40);
            int stratum = data[1] & 0xff;
            boolean unsynchronized = (data[0] & 0xc0) == 0xc0;
            if (answer.getLength() < 48 || unsynchronized || (data[0] & 7) != 4 || stratum < 1 || stratum > 15
                    || serverSent < MIN_MS || serverSent > MAX_MS || serverSent < serverReceived) {
                throw new IOException("not a usable NTP answer");
            }
            long travel = Math.max(0, (received - sent) - (serverSent - serverReceived));
            if (travel > MAX_ROUND_TRIP_MS) throw new IOException("answer too slow to be exact");
            return serverSent + travel / 2 - received;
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
