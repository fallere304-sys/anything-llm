package com.z4motioncam;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import org.junit.Test;

public class LiveHlsTest {
    private static final byte[] PICTURE = new byte[500];

    static {
        PICTURE[3] = 1;
        PICTURE[4] = 0x65;
    }

    private long now;
    private final AuthLimiter.Clock clock = new AuthLimiter.Clock() {
        @Override
        public long nowMs() {
            return now;
        }
    };

    private LiveHls hls(long firstSeq) {
        LiveHls h = new LiveHls(firstSeq, clock);
        h.setAvailable(true);
        return h;
    }

    /** Ten pictures a second, a key picture every two seconds. */
    private static void feed(LiveHls hls, int from, int to) {
        for (int i = from; i < to; i++) hls.add(PICTURE, i % 20 == 0, i * 100_000L);
    }

    @Test
    public void segmentsAreCutAtKeyPictures() throws Exception {
        LiveHls hls = hls(100);
        assertNull(hls.playlist("a", 0));
        feed(hls, 0, 61);
        String list = hls.playlist("a", 0);
        assertTrue(list, list.contains("#EXT-X-MEDIA-SEQUENCE:100\n"));
        assertTrue(list, list.contains("#EXTINF:2.000,\nseg100.ts\n"));
        assertTrue(list, list.contains("seg102.ts"));
        assertNotNull(hls.segment(101));
        assertNull(hls.segment(103));
    }

    @Test
    public void oldSegmentsLeaveThePlaylistBeforeTheyLeaveMemory() throws Exception {
        LiveHls hls = hls(0);
        feed(hls, 0, 301); // segments 0..14
        String list = hls.playlist("a", 0);
        assertTrue(list, list.contains("#EXT-X-MEDIA-SEQUENCE:8\n"));
        assertFalse(list, list.contains("seg7.ts"));
        assertNull(hls.segment(3));
        assertNotNull(hls.segment(4)); // still there for a slow player
        hls.reset();
        assertNull(hls.playlist("a", 0));
        assertNull(hls.segment(14));
        feed(hls, 400, 441);
        assertTrue(hls.playlist("a", 0).contains("#EXT-X-DISCONTINUITY\n"));
    }

    @Test
    public void theDiscontinuityCountRisesWhenTheMarkLeavesThePlaylist() throws Exception {
        LiveHls hls = hls(0);
        feed(hls, 0, 41); // segments 0, 1
        feed(hls, 100, 221); // after a pause: segments 2..7, the mark is on 2
        String list = hls.playlist("a", 0);
        assertTrue(list, list.contains("#EXT-X-DISCONTINUITY-SEQUENCE:0\n"));
        assertTrue(list, list.contains("#EXT-X-DISCONTINUITY\n#EXTINF:2.000,\nseg2.ts"));
        feed(hls, 221, 261); // segments 8, 9: the list starts after 2
        list = hls.playlist("a", 0);
        assertTrue(list, list.contains("#EXT-X-DISCONTINUITY-SEQUENCE:1\n"));
        assertFalse(list, list.contains("#EXT-X-DISCONTINUITY\n"));
    }

    @Test
    public void keyPicturesAlwaysCarryTheParameterSetsAndOneDelimiter() {
        byte[] config = {0, 0, 0, 1, 0x67, 1, 0, 0, 0, 1, 0x68, 2};
        byte[] idr = {0, 0, 0, 1, 0x65, 3};
        byte[] whole = TsMuxer.keyUnit(config, idr);
        assertEquals(config.length + idr.length, whole.length);
        assertTrue(whole == TsMuxer.keyUnit(config, whole)); // the encoder repeated them itself
        assertNull(TsMuxer.keyUnit(new byte[0], idr));
        byte[] delimited = {0, 0, 0, 1, 0x09, 0x10, 0, 0, 0, 1, 0x65, 3};
        for (byte[] au : new byte[][] {idr, delimited}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            new TsMuxer().frame(out, au, true, 0);
            byte[] ts = out.toByteArray();
            int delimiters = 0;
            for (int i = 0; i + 3 < ts.length; i++) {
                if (ts[i] == 0 && ts[i + 1] == 0 && ts[i + 2] == 1 && ts[i + 3] == 0x09) delimiters++;
            }
            assertEquals(1, delimiters);
        }
    }

    @Test
    public void askingForThePlaylistMakesThePictureWanted() throws Exception {
        LiveHls hls = hls(0);
        assertFalse(hls.isWanted());
        hls.playlist("a", 0);
        assertTrue(hls.isWanted());
    }

    @Test
    public void aPausedPlayerThatKeepsAskingStopsTheEncoder() throws Exception {
        LiveHls hls = hls(0);
        hls.playlist("a", 0);
        for (int i = 0; i < 30; i++) { // playlist only, every two seconds, for a minute
            now += 2_000;
            hls.playlist("a", 0);
        }
        assertFalse(hls.isWanted());
        // It plays again: asking for a segment (even a gone one) is enough.
        hls.segment(999);
        assertTrue(hls.isWanted());
        now += LiveHls.WANTED_MS;
        assertFalse(hls.isWanted());
    }

    @Test
    public void aPlayingPlayerKeepsTheEncoderAndANewOneGetsTimeToStart() throws Exception {
        LiveHls hls = hls(0);
        for (int i = 0; i < 60; i++) {
            now += 2_000;
            hls.playlist("a", 0);
            hls.segment(i);
            assertTrue(hls.isWanted());
        }
        now += 60_000;
        assertFalse(hls.isWanted());
        hls.playlist("a", 0); // back after silence
        assertTrue(hls.isWanted());
        for (int i = 0; i < 20; i++) {
            now += 2_000;
            hls.playlist("a", 0);
        }
        assertFalse(hls.isWanted());
        hls.playlist("b", 0); // another player
        assertTrue(hls.isWanted());
    }

    @Test
    public void nothingIsKeptOrWaitedForWhileTheCameraCannotEncode() throws Exception {
        LiveHls hls = hls(0);
        feed(hls, 0, 61);
        hls.setAvailable(false);
        assertNull(hls.segment(0));
        long before = System.nanoTime();
        assertNull(hls.playlist("a", 10_000));
        assertTrue(System.nanoTime() - before < 2_000_000_000L);
    }

    @Test
    public void heatAndALowBatteryForbidTheSecondEncoder() {
        assertTrue(LiveHls.mayEncode(ThermalPolicy.Level.NORMAL, 100));
        assertTrue(LiveHls.mayEncode(ThermalPolicy.Level.WARM, LiveHls.MIN_BATTERY_PCT));
        assertTrue(LiveHls.mayEncode(ThermalPolicy.Level.NORMAL, -1));
        assertFalse(LiveHls.mayEncode(ThermalPolicy.Level.NORMAL, LiveHls.MIN_BATTERY_PCT - 1));
        assertFalse(LiveHls.mayEncode(ThermalPolicy.Level.HOT, 100));
        assertFalse(LiveHls.mayEncode(ThermalPolicy.Level.CRITICAL, 100));
    }

    @Test
    public void ticketsRunOutAndBelongToOnePasswordAndAddress() {
        LiveTickets tickets = new LiveTickets(clock);
        String id = tickets.issue("1.2.3.4", "secret");
        assertEquals(32, id.length());
        assertTrue(tickets.admits(id, "secret", "1.2.3.4"));
        assertFalse(tickets.admits(id, "secret", "1.2.3.5"));
        assertTrue(tickets.valid(id, "secret"));
        assertFalse(tickets.valid("0" + id.substring(1) + "x", "secret"));
        for (long t = 0; t < LiveTickets.LIFETIME_MS; t += LiveTickets.IDLE_MS / 2) {
            assertTrue(tickets.valid(id, "secret")); // in use: it lasts
            now += LiveTickets.IDLE_MS / 2;
        }
        assertFalse(tickets.valid(id, "secret")); // but not for ever
        String unused = tickets.issue("1.2.3.4", "secret");
        now += LiveTickets.IDLE_MS;
        assertFalse(tickets.valid(unused, "secret"));

        String second = tickets.issue("1.2.3.4", "secret");
        assertFalse(tickets.valid(second, "changed"));

        String first = tickets.issue("a", "p");
        for (int i = 0; i < LiveTickets.MAX; i++) tickets.issue("a", "p");
        assertFalse(tickets.valid(first, "p"));
    }

    @Test
    public void packetsAreWhole() {
        TsMuxer mux = new TsMuxer();
        for (int size : new int[] {1, 150, 154, 155, 156, 157, 183, 184, 185, 1000}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            mux.tables(out);
            mux.frame(out, new byte[size], true, 1_000_000L);
            byte[] ts = out.toByteArray();
            assertEquals(size + " bytes", 0, ts.length % TsMuxer.PACKET);
            for (int i = 0; i < ts.length; i += TsMuxer.PACKET) assertEquals(0x47, ts[i]);
        }
    }

    @Test
    public void thePacketsCarryThePictureUnchanged() {
        TsMuxer mux = new TsMuxer();
        for (int size : new int[] {1, 150, 156, 157, 163, 164, 165, 183, 184, 400, 5000}) {
            byte[] au = new byte[size];
            for (int i = 0; i < size; i++) au[i] = (byte) (i * 7 + 1);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            mux.frame(out, au, false, 2_000_000L);
            byte[] ts = out.toByteArray();
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            for (int i = 0; i < ts.length; i += TsMuxer.PACKET) {
                int from = 4 + ((ts[i + 3] & 0x20) != 0 ? 1 + (ts[i + 4] & 0xFF) : 0);
                payload.write(ts, i + from, TsMuxer.PACKET - from);
            }
            byte[] pes = payload.toByteArray();
            assertEquals(20 + size, pes.length); // PES header, delimiter, picture
            assertEquals(0x09, pes[18]);
            assertArrayEquals(au, java.util.Arrays.copyOfRange(pes, 20, pes.length));
        }
    }

    @Test
    public void croppingAndTurningMatchThePlainDefinition() {
        int w = 12;
        int h = 10;
        int cw = 8;
        int ch = 6;
        byte[] src = new byte[w * h * 3 / 2];
        for (int i = 0; i < src.length; i++) src[i] = (byte) i;
        for (int degrees : new int[] {0, 90, 180, 270}) {
            byte[] dst = new byte[cw * ch * 3 / 2];
            Nv21.cropRotate(src, w, h, cw, ch, degrees, dst);
            int outW = degrees % 180 == 0 ? cw : ch;
            for (int y = 0; y < ch; y++) {
                for (int x = 0; x < cw; x++) {
                    int ox = degrees == 0 ? x : degrees == 90 ? ch - 1 - y : degrees == 180 ? cw - 1 - x : y;
                    int oy = degrees == 0 ? y : degrees == 90 ? x : degrees == 180 ? ch - 1 - y : cw - 1 - x;
                    // The crop starts at (2, 2).
                    assertEquals(degrees + " Y", src[(y + 2) * w + x + 2], dst[oy * outW + ox]);
                }
            }
            for (int y = 0; y < ch / 2; y++) {
                for (int x = 0; x < cw / 2; x++) {
                    int hw = cw / 2;
                    int hh = ch / 2;
                    int ox = degrees == 0 ? x : degrees == 90 ? hh - 1 - y : degrees == 180 ? hw - 1 - x : y;
                    int oy = degrees == 0 ? y : degrees == 90 ? x : degrees == 180 ? hh - 1 - y : hw - 1 - x;
                    int from = w * h + (y + 1) * w + (x + 1) * 2;
                    int to = cw * ch + (oy * (outW / 2) + ox) * 2;
                    assertEquals(degrees + " V", src[from], dst[to]);
                    assertEquals(degrees + " U", src[from + 1], dst[to + 1]);
                }
            }
        }
    }

    @Test
    public void framesAreTurnedClockwise() {
        // 4 x 2 brightness 0..7, two colour pairs.
        byte[] src = {0, 1, 2, 3, 4, 5, 6, 7, 10, 11, 12, 13};
        byte[] dst = new byte[12];
        Nv21.cropRotate(src, 4, 2, 4, 2, 90, dst);
        assertArrayEquals(new byte[] {4, 0, 5, 1, 6, 2, 7, 3, 10, 11, 12, 13}, dst);
        Nv21.cropRotate(src, 4, 2, 4, 2, 180, dst);
        assertArrayEquals(new byte[] {7, 6, 5, 4, 3, 2, 1, 0, 12, 13, 10, 11}, dst);
        Nv21.cropRotate(src, 4, 2, 4, 2, 270, dst);
        assertArrayEquals(new byte[] {3, 7, 2, 6, 1, 5, 0, 4, 12, 13, 10, 11}, dst);
    }
}
