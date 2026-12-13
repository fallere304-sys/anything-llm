package com.z4motioncam;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * The live picture as HLS, so that an iPhone can show it picture-in-picture (the MJPEG stream of the
 * camera page cannot be). Holds the last few segments in memory. Pictures are only encoded while
 * someone keeps asking ({@link #isWanted}). Pure Java; all methods are thread-safe.
 */
final class LiveHls {
    static final long SEGMENT_US = 2_000_000L;
    static final int TARGET_SECONDS = 3;
    private static final int KEEP = 6;
    private static final long WANTED_MS = 15_000L;
    /** Pictures further apart than this do not belong to one segment (the camera paused). */
    private static final long GAP_US = 4_000_000L;
    private static final int MAX_WAITERS = 4;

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
    private ByteArrayOutputStream current;
    private long startUs;
    private long lastUs;
    private long nextSeq;
    private long discontinuitySeq;
    private boolean breakPending;
    private long requestedAtMs = Long.MIN_VALUE / 2;
    private int waiters;
    private boolean closed;

    LiveHls() {
        this(System.currentTimeMillis() / 1000);
    }

    /** @param firstSeq differs from start to start, so that a player never mixes up old segments */
    LiveHls(long firstSeq) {
        nextSeq = firstSeq;
    }

    private static long nowMs() {
        return System.nanoTime() / 1_000_000L;
    }

    synchronized boolean isWanted() {
        return nowMs() - requestedAtMs < WANTED_MS;
    }

    synchronized void add(byte[] au, boolean key, long ptsUs) {
        if (current != null && (ptsUs - lastUs > GAP_US || ptsUs <= lastUs)) drop();
        if (current != null && key && ptsUs - startUs >= SEGMENT_US - 100_000L) finish(ptsUs);
        if (current == null) {
            if (!key) return; // a segment must be playable on its own
            current = new ByteArrayOutputStream(256 * 1024);
            muxer.tables(current);
            startUs = ptsUs;
        }
        muxer.frame(current, au, key, ptsUs);
        lastUs = ptsUs;
    }

    private void finish(long endUs) {
        segments.add(new Segment(nextSeq++, (endUs - startUs) / 1000, current.toByteArray(), breakPending));
        breakPending = false;
        current = null;
        while (segments.size() > KEEP) {
            if (segments.remove(0).discontinuity) discontinuitySeq++;
        }
        notifyAll();
    }

    private void drop() {
        current = null;
        breakPending = true;
    }

    /** The camera stopped: nothing old must be shown as live afterwards. */
    synchronized void reset() {
        for (Segment s : segments) {
            if (s.discontinuity) discontinuitySeq++;
        }
        segments.clear();
        drop();
    }

    synchronized void close() {
        closed = true;
        notifyAll();
    }

    /**
     * The playlist; asking for it keeps the encoder running. Waits for the first two segments.
     *
     * @return null when there is no picture
     */
    synchronized String playlist(long waitMs) throws InterruptedException {
        requestedAtMs = nowMs();
        if (segments.size() < 2 && waiters < MAX_WAITERS) {
            waiters++;
            try {
                long deadline = nowMs() + waitMs;
                for (long left = waitMs; segments.size() < 2 && !closed && left > 0; left = deadline - nowMs()) {
                    wait(left);
                }
            } finally {
                waiters--;
            }
            requestedAtMs = nowMs();
        }
        if (segments.isEmpty()) return null;
        StringBuilder sb = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:");
        sb.append(TARGET_SECONDS).append("\n#EXT-X-MEDIA-SEQUENCE:").append(segments.get(0).seq)
                .append("\n#EXT-X-DISCONTINUITY-SEQUENCE:").append(discontinuitySeq).append('\n');
        for (Segment s : segments) {
            if (s.discontinuity) sb.append("#EXT-X-DISCONTINUITY\n");
            long ms = Math.min(TARGET_SECONDS * 1000L, s.ms);
            sb.append("#EXTINF:").append(ms / 1000).append('.').append(ms % 1000 / 100).append(ms % 100 / 10)
                    .append(ms % 10).append(",\nseg").append(s.seq).append(".ts\n");
        }
        return sb.toString();
    }

    synchronized byte[] segment(long seq) {
        requestedAtMs = nowMs();
        for (Segment s : segments) {
            if (s.seq == seq) return s.data;
        }
        return null;
    }
}
