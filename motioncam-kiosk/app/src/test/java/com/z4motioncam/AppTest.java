package com.z4motioncam;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class AppTest {
    @Test
    public void restartIsQuickAtFirstThenBacksOffInACrashLoop() {
        assertEquals(3_000L, App.restartDelayMs(0, 1_000_000L));
        assertEquals(3_000L, App.restartDelayMs(1_000_000L - 120_000L, 1_000_000L));
        assertEquals(60_000L, App.restartDelayMs(1_000_000L - 10_000L, 1_000_000L));
    }
}
