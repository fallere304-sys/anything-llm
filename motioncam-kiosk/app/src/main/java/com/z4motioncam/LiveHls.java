package com.z4motioncam;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * The live picture as HLS, so that an iPhone can show it picture-in-picture (the MJPEG stream of the
 * camera page cannot be). Holds the last few segments in memory. Pictures are only encoded while a
 * player is really playing ({@link #isWanted}): fetching segments keeps it going, asking for the
 * playlist alone (a paused player does that for ever) only for a short start-up time. Pure Java; all
 * methods are thread-safe.
 */
final class LiveHls {
    static final long SEGMENT_US = 2_000_000L;
    static final int TARGET_SECONDS = 3;
    /** A key picture at least this long after the start of a segment begins the next one. */
    private static final long MIN_CUT_US = 1_500_000L;
    /** Segments named in the playlist: more than three target durations even when they are short. */
    private static final int LISTED = 7;
    /** Segments that left the playlist stay fetchable for a while: a slow player still asks for them. */
    private static final int STORED = LISTED + 4;
    /** iPhones stall at the live edge when they start with less than this. */
    static final int START_SEGMENTS = 3;
    /** Encoding stops this long after the last segment was fetched. */
    static final long WANTED_MS = 15_000L;
    /** A new player has this long from its first playlist request to fetch its first segment. */
    static final long START_GRACE_MS = 20_000L;
    /** Below this battery level the second encoder stays off (the plain live picture still works). */
    static final int MIN_BATTERY_PCT = 30;
    /** Pictures further apart than this do not belong to one segment (the camera paused). */
    private static final long GAP_US = 4_000_000L;
    private static final int MAX_WAITERS = 4;
    /** Players remembered, so that only a new one gets the start-up time. */
    private static final int MAX_PLAYERS = 8;

    private static final class Segment {
        final long seq;
        final long ms;
        final byte[] data;
        final boolean discontinuity;

        Segment(long seq, long ms, byte[] data, boolean discontinuity) {
            this.seq = seq;
            this.ms = ms;
            this.data = data;
            this.discontinuity = discontinuity;
        }
    }

    private final TsMuxer muxer = new TsMuxer();
    private final List<Segment> segments = new ArrayList<>();
    private final List<String> players = new ArrayList<>();
    /** The segment being written; reused, so that a long view does not churn the memory. */
    private final ByteArrayOutputStream current = new ByteArrayOutputStream(1024);
    private boolean open;
    private long startUs;
    private long lastUs;
    private long nextSeq;
    private long discontinuitySeq;
    private boolean breakPending;
    private final AuthLimiter.Clock clock;
    private long listAskedMs = Long.MIN_VALUE / 2;
    private long segmentAskedMs = Long.MIN_VALUE / 2;
    private long startedMs = Long.MIN_VALUE / 2;
    private int waiters;
    /** The camera runs and may encode; while false nobody is made to wait. */
    private boolean available;
    private boolean closed;

    LiveHls() {
        this(System.currentTimeMillis() / 1000, LiveTickets.MONOTONIC);
    }

    /** @param firstSeq differs from start to start, so that a player never mixes up old segments */
    LiveHls(long firstSeq, AuthLimiter.Clock clock) {
        nextSeq = firstSeq;
        this.clock = clock;
    }

    /** Whether the phone can afford the second encoder right now. */
    static boolean mayEncode(ThermalPolicy.Level level, int batteryPct) {
        if (level.ordinal() >= ThermalPolicy.Level.HOT.ordinal()) return false;
        return batteryPct < 0 || batteryPct >= MIN_BATTERY_PCT; // -1: the level cannot be read
    }

    synchronized void setAvailable(boolean on) {
        if (available == on) return;
        available = on;
        if (!on) reset();
        notifyAll();
    }

    synchronized boolean isAvailable() {
        return available;
    }

    synchronized boolean isWanted() {
        long now = clock.nowMs();
        return now - segmentAskedMs < WANTED_MS
                || (now - listAskedMs < WANTED_MS && now - startedMs < START_GRACE_MS);
    }

    synchronized void add(byte[] au, boolean key, long ptsUs) {
        if (open && (ptsUs - lastUs > GAP_US || ptsUs <= lastUs)) drop();
        if (open && key && ptsUs - startUs >= MIN_CUT_US) finish(ptsUs);
        if (!open) {
            if (!key) return; // a segment must be playable on its own
            open = true;
            current.reset();
            muxer.tables(current);
            startUs = ptsUs;
        }
        muxer.frame(current, au, key, ptsUs);
        lastUs = ptsUs;
    }

    private void finish(long endUs) {
        segments.add(new Segment(nextSeq++, (endUs - startUs) / 1000, current.toByteArray(), breakPending));
        breakPending = false;
        open = false;
        // The count goes up when a marked segment leaves the playlist, not when it leaves memory.
        if (segments.size() > LISTED && segments.get(segments.size() - LISTED - 1).discontinuity) {
            discontinuitySeq++;
        }
        while (segments.size() > STORED) segments.remove(0);
        notifyAll();
    }

    private void drop() {
        open = false;
        breakPending = true;
    }

    private int firstListed() {
        return Math.max(0, segments.size() - LISTED);
    }

    /** Encoding stopped: nothing old must be kept, or shown as live afterwards. */
    synchronized void reset() {
        for (int i = firstListed(); i < segments.size(); i++) {
            if (segments.get(i).discontinuity) discontinuitySeq++;
        }
        segments.clear();
        drop();
    }

    synchronized void close() {
        closed = true;
        notifyAll();
    }

    /**
     * The playlist. Waits for the first {@link #START_SEGMENTS} segments while the camera can deliver them.
     *
     * @param player differs for every newly started player (not for its reloads)
     * @return null when there is no picture
     */
    synchronized String playlist(String player, long waitMs) throws InterruptedException {
        long now = clock.nowMs();
        if (!players.contains(player)) {
            if (players.size() >= MAX_PLAYERS) players.remove(0);
            players.add(player);
            startedMs = now;
        } else if (now - listAskedMs >= WANTED_MS && now - segmentAskedMs >= WANTED_MS) {
            startedMs = now; // silent for a while and back again: a fresh start
        }
        listAskedMs = now;
        if (!available) return null;
        if (segments.size() < START_SEGMENTS && waiters < MAX_WAITERS) {
            waiters++;
            try {
                long deadline = now + waitMs;
                for (long left = waitMs; segments.size() < START_SEGMENTS && available && !closed && isWanted() && left > 0;
                        left = deadline - clock.nowMs()) {
                    wait(Math.min(left, 1000L));
                }
            } finally {
                waiters--;
            }
        }
        if (segments.isEmpty()) return null;
        StringBuilder sb = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:");
        sb.append(TARGET_SECONDS).append("\n#EXT-X-MEDIA-SEQUENCE:").append(segments.get(firstListed()).seq)
                .append("\n#EXT-X-DISCONTINUITY-SEQUENCE:").append(discontinuitySeq).append('\n');
        for (Segment s : segments.subList(firstListed(), segments.size())) {
            if (s.discontinuity) sb.append("#EXT-X-DISCONTINUITY\n");
            long ms = Math.min(TARGET_SECONDS * 1000L, s.ms);
            sb.append("#EXTINF:").append(ms / 1000).append('.').append(ms % 1000 / 100).append(ms % 100 / 10)
                    .append(ms % 10).append(",\nseg").append(s.seq).append(".ts\n");
        }
        return sb.toString();
    }

    /** A player asking for a segment is playing, even when that segment is already gone. */
    synchronized byte[] segment(long seq) {
        segmentAskedMs = clock.nowMs();
        for (Segment s : segments) {
            if (s.seq == seq) return s.data;
        }
        return null;
    }
}
