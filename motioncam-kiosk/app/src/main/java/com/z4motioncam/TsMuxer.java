package com.z4motioncam;

import java.io.ByteArrayOutputStream;

/**
 * Writes H.264 (Annex B) access units as MPEG-TS, the container iPhones play over HLS. Android 5-7
 * cannot write it themselves (MediaMuxer only knows MP4 there). Video only. Pure Java.
 */
final class TsMuxer {
    static final int PACKET = 188;
    private static final int PID_PMT = 0x1000;
    private static final int PID_VIDEO = 0x100;
    /** A picture is shown this long after its clock reference (90 kHz): room for the decoder. */
    private static final long DECODE_DELAY = 18_000L;

    private int patCounter;
    private int pmtCounter;
    private int videoCounter;
    /** Reused for every packet and picture: hundreds of packets a second would otherwise be garbage. */
    private final byte[] packet = new byte[PACKET];
    /** The PES header followed by the access unit delimiter; the time stamp is filled in per picture. */
    private final byte[] head = {0, 0, 1, (byte) 0xE0, 0, 0, (byte) 0x80, (byte) 0x80, 5, 0, 0, 0, 0, 0,
            0, 0, 0, 1, 0x09, (byte) 0xF0};

    /** PAT and PMT: every segment starts with them so it can be played on its own. */
    void tables(ByteArrayOutputStream out) {
        byte[] pat = {0x00, (byte) 0xB0, 13, 0, 1, (byte) 0xC1, 0, 0, 0, 1,
                (byte) (0xE0 | PID_PMT >> 8), (byte) PID_PMT};
        section(out, 0, patCounter++, pat);
        byte[] pmt = {0x02, (byte) 0xB0, 18, 0, 1, (byte) 0xC1, 0, 0,
                (byte) (0xE0 | PID_VIDEO >> 8), (byte) PID_VIDEO, (byte) 0xF0, 0,
                0x1B, (byte) (0xE0 | PID_VIDEO >> 8), (byte) PID_VIDEO, (byte) 0xF0, 0};
        section(out, PID_PMT, pmtCounter++, pmt);
    }

    private static void section(ByteArrayOutputStream out, int pid, int counter, byte[] body) {
        byte[] p = new byte[PACKET];
        p[0] = 0x47;
        p[1] = (byte) (0x40 | pid >> 8);
        p[2] = (byte) pid;
        p[3] = (byte) (0x10 | (counter & 15));
        p[4] = 0; // pointer field
        System.arraycopy(body, 0, p, 5, body.length);
        int crc = crc32(body, body.length);
        int at = 5 + body.length;
        for (int i = 0; i < 4; i++) p[at + i] = (byte) (crc >>> (24 - 8 * i));
        for (int i = at + 4; i < PACKET; i++) p[i] = (byte) 0xFF;
        out.write(p, 0, PACKET);
    }

    /** CRC-32 as MPEG uses it (not the same as java.util.zip.CRC32). */
    static int crc32(byte[] data, int length) {
        int crc = -1;
        for (int i = 0; i < length; i++) {
            crc ^= (data[i] & 0xFF) << 24;
            for (int b = 0; b < 8; b++) crc = crc < 0 ? (crc << 1) ^ 0x04C11DB7 : crc << 1;
        }
        return crc;
    }

    /** The type of the next NAL unit from {@code from[0]} on (which is moved past it); -1 = none. */
    private static int nextNal(byte[] au, int[] from) {
        for (int i = from[0]; i + 3 < au.length; i++) {
            if (au[i] == 0 && au[i + 1] == 0 && au[i + 2] == 1) {
                from[0] = i + 3;
                return au[i + 3] & 0x1F;
            }
        }
        return -1;
    }

    /** Does this Annex B data hold a NAL unit of this type (5 = key picture, 7 = SPS, 9 = delimiter)? */
    static boolean hasNal(byte[] au, int type) {
        int[] at = {0};
        for (int t = nextNal(au, at); t >= 0; t = nextNal(au, at)) {
            if (t == type) return true;
        }
        return false;
    }

    /**
     * A key picture that can be decoded on its own: encoders differ in whether they repeat SPS and
     * PPS in front of it. Null when neither the picture nor {@code config} has them.
     */
    static byte[] keyUnit(byte[] config, byte[] data) {
        if (hasNal(data, 7)) return data;
        if (!hasNal(config, 7)) return null;
        byte[] whole = new byte[config.length + data.length];
        System.arraycopy(config, 0, whole, 0, config.length);
        System.arraycopy(data, 0, whole, config.length, data.length);
        return whole;
    }

    /** One picture. {@code au} starts with a start code; key pictures carry SPS and PPS themselves. */
    void frame(ByteArrayOutputStream out, byte[] au, boolean key, long ptsUs) {
        long clock = ptsUs * 9 / 100;
        long pts = (clock + DECODE_DELAY) & 0x1FFFFFFFFL;
        head[9] = (byte) (0x21 | ((pts >> 29) & 0x0E));
        head[10] = (byte) (pts >> 22);
        head[11] = (byte) (((pts >> 14) & 0xFE) | 1);
        head[12] = (byte) (pts >> 7);
        head[13] = (byte) (((pts << 1) & 0xFE) | 1);

        // Some encoders write the delimiter themselves; two would read as an empty picture.
        int headLength = nextNal(au, new int[] {0}) == 9 ? 14 : head.length;
        int total = headLength + au.length;
        int off = 0;
        boolean first = true;
        byte[] p = packet;
        while (off < total) {
            p[0] = 0x47;
            p[1] = (byte) ((first ? 0x40 : 0) | PID_VIDEO >> 8);
            p[2] = (byte) PID_VIDEO;
            int left = total - off;
            int adaptation = first ? 8 : 0; // length byte, flags, 6 bytes clock reference
            if (left < PACKET - 4 - adaptation) adaptation = PACKET - 4 - left; // stuffing
            p[3] = (byte) ((adaptation > 0 ? 0x30 : 0x10) | (videoCounter++ & 15));
            if (adaptation > 0) {
                p[4] = (byte) (adaptation - 1);
                if (adaptation > 1) {
                    int used = 6;
                    p[5] = 0;
                    if (first) {
                        p[5] = (byte) (key ? 0x50 : 0x10); // random access, clock reference
                        long pcr = clock & 0x1FFFFFFFFL;
                        p[6] = (byte) (pcr >> 25);
                        p[7] = (byte) (pcr >> 17);
                        p[8] = (byte) (pcr >> 9);
                        p[9] = (byte) (pcr >> 1);
                        p[10] = (byte) (((pcr & 1) << 7) | 0x7E);
                        p[11] = 0;
                        used = 12;
                    }
                    for (int i = used; i < 4 + adaptation; i++) p[i] = (byte) 0xFF;
                }
            }
            int n = PACKET - 4 - adaptation;
            int at = 4 + adaptation;
            int fromHead = Math.max(0, Math.min(n, headLength - off));
            if (fromHead > 0) System.arraycopy(head, off, p, at, fromHead);
            if (n > fromHead) System.arraycopy(au, off + fromHead - headLength, p, at + fromHead, n - fromHead);
            off += n;
            first = false;
            out.write(p, 0, PACKET);
        }
    }
}
