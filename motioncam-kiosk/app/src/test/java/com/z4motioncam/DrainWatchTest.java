package com.z4motioncam;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DrainWatchTest {
    private static final long M = 60_000L;

    @Test
    public void fallingWhileChargingIsReportedOncePerWindow() {
        DrainWatch w = new DrainWatch();
        assertNull(w.observe(0, 90, true));
        assertNull(w.observe(29 * M, 84, true));
        String s = w.observe(30 * M, 84, true);
        assertNotNull(s);
        assertTrue(s, s.contains("6%") && s.contains("84%"));
        assertNull(w.observe(31 * M, 83, true));
        assertNotNull(w.observe(60 * M, 78, true));
    }

    @Test
    public void aSmallDipOrARiseIsNormal() {
        DrainWatch w = new DrainWatch();
        w.observe(0, 100, true);
        assertNull(w.observe(30 * M, 98, true));
        w.observe(31 * M, 99, true); // went up: start over
        assertNull(w.observe(61 * M, 99, true));
    }

    @Test
    public void unpluggedIsNotThisProblem() {
        DrainWatch w = new DrainWatch();
        w.observe(0, 90, true);
        w.observe(10 * M, 85, false);
        assertNull(w.observe(40 * M, 70, true));
    }
}
