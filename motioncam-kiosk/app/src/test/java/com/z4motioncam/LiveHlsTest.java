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

    /** Ten pictures a second, a key picture every two seconds. */
    private static void feed(LiveHls hls, int from, int to) {
        for (int i = from; i < to; i++) hls.add(PICTURE, i % 20 == 0, i * 100_000L);
    }

    @Test
    public void segmentsAreCutAtKeyPictures() throws Exception {
        LiveHls hls = new LiveHls(100);
        assertNull(hls.playlist(0));
        feed(hls, 0, 61);
        String list = hls.playlist(0);
        assertTrue(list, list.contains("#EXT-X-MEDIA-SEQUENCE:100\n"));
        assertTrue(list, list.contains("#EXTINF:2.000,\nseg100.ts\n"));
        assertTrue(list, list.contains("seg102.ts"));
        assertNotNull(hls.segment(101));
        assertNull(hls.segment(103));
    }

    @Test
    public void onlyTheLastSixAreKeptAndAResetLeavesNothingOld() throws Exception {
        LiveHls hls = new LiveHls(0);
        feed(hls, 0, 201);
        assertNull(hls.segment(3));
        assertNotNull(hls.segment(4));
        hls.reset();
        assertNull(hls.playlist(0));
        assertNull(hls.segment(4));
        feed(hls, 300, 341);
        assertTrue(hls.playlist(0).contains("#EXT-X-DISCONTINUITY\n"));
    }

    @Test
    public void askingForThePlaylistMakesThePictureWanted() throws Exception {
        LiveHls hls = new LiveHls(0);
        assertFalse(hls.isWanted());
        hls.playlist(0);
        assertTrue(hls.isWanted());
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
