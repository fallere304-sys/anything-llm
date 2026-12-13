package com.z4motioncam;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/** The duration and creation times in an MP4's moov box (a few small reads and writes; no decoding). */
final class Mp4Info {
    private static final int MOOV = 0x6d6f6f76; // "moov"
    private static final int MVHD = 0x6d766864; // "mvhd"

    private Mp4Info() {}

    /** Duration in milliseconds, or -1 when it cannot be read. */
    static long durationMs(File f) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(f, "r");
            long len = raf.length();
            long[] moov = findBox(raf, 0, len, MOOV);
            if (moov == null) return -1;
            long[] mvhd = findBox(raf, moov[0], moov[1], MVHD);
            if (mvhd == null) return -1;
            raf.seek(mvhd[0]);
            int version = raf.readInt() >>> 24;
            long timescale;
            long duration;
            if (version == 1) {
                raf.skipBytes(16); // creation + modification time (64-bit)
                timescale = raf.readInt() & 0xFFFFFFFFL;
                duration = raf.readLong();
            } else {
                raf.skipBytes(8);
                timescale = raf.readInt() & 0xFFFFFFFFL;
                duration = raf.readInt() & 0xFFFFFFFFL;
            }
            return timescale == 0 || duration < 0 ? -1 : duration * 1000 / timescale;
        } catch (IOException e) {
            return -1;
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {
                    // ignore
                }
            }
        }
    }

    private static final int TRAK = 0x7472616b; // "trak"
    private static final int TKHD = 0x746b6864; // "tkhd"
    private static final int MDIA = 0x6d646961; // "mdia"
    private static final int MDHD = 0x6d646864; // "mdhd"
    /** MP4 counts seconds from 1904, in UTC. */
    static final long MP4_EPOCH_OFFSET_S = 2_082_844_800L;

    /**
     * Overwrites the creation and modification times of the movie and its tracks in place (nothing
     * moves); false when the file cannot be read or written.
     */
    static boolean setCreationTime(File f, long unixMs) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(f, "rw");
            long seconds = unixMs / 1000 + MP4_EPOCH_OFFSET_S;
            long[] moov = findBox(raf, 0, raf.length(), MOOV);
            if (moov == null) return false;
            long[] mvhd = findBox(raf, moov[0], moov[1], MVHD);
            if (mvhd == null) return false;
            writeTimes(raf, mvhd, seconds);
            long pos = moov[0];
            long[] trak;
            while ((trak = findBox(raf, pos, moov[1], TRAK)) != null) {
                long[] tkhd = findBox(raf, trak[0], trak[1], TKHD);
                if (tkhd != null) writeTimes(raf, tkhd, seconds);
                long[] mdia = findBox(raf, trak[0], trak[1], MDIA);
                long[] mdhd = mdia == null ? null : findBox(raf, mdia[0], mdia[1], MDHD);
                if (mdhd != null) writeTimes(raf, mdhd, seconds);
                pos = trak[1];
            }
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {
                    // ignore
                }
            }
        }
    }

    /** The full-box header is followed by creation then modification time (32 bit, 64 in version 1). */
    private static void writeTimes(RandomAccessFile raf, long[] box, long seconds) throws IOException {
        if (box[1] - box[0] < 20) return;
        raf.seek(box[0]);
        boolean wide = raf.readInt() >>> 24 == 1;
        for (int i = 0; i < 2; i++) {
            if (wide) raf.writeLong(seconds);
            else raf.writeInt((int) seconds);
        }
    }

    /** Searches boxes in [start, end) for {@code type}; returns {payloadStart, payloadEnd} or null. */
    private static long[] findBox(RandomAccessFile raf, long start, long end, int type) throws IOException {
        long pos = start;
        while (pos + 8 <= end) {
            raf.seek(pos);
            long size = raf.readInt() & 0xFFFFFFFFL;
            int t = raf.readInt();
            int header = 8;
            if (size == 1) {
                size = raf.readLong();
                header = 16;
            } else if (size == 0) {
                size = end - pos;
            }
            if (size < header || pos + size > end) return null;
            if (t == type) return new long[] {pos + header, pos + size};
            pos += size;
        }
        return null;
    }
}
