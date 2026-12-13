package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class StartNoticeTest {
    /** 2026-09-29 05:00:00 Japan time. */
    private static final long FIVE = 1_790_625_600_000L;

    @Test
    public void aCancelledOffIsShownForADay() {
        assertEquals(0, StartNotice.shownSince(0, FIVE));
        assertEquals(FIVE, StartNotice.shownSince(FIVE, FIVE));
        assertEquals(FIVE, StartNotice.shownSince(FIVE, FIVE + StartNotice.SHOWN_MS - 1));
        assertEquals(0, StartNotice.shownSince(FIVE, FIVE + StartNotice.SHOWN_MS));
        // The clock was corrected backwards since: still worth telling.
        assertEquals(FIVE, StartNotice.shownSince(FIVE, FIVE - 60_000L));
    }

    @Test
    public void theRecordNamesTheTimeInJapan() {
        assertTrue(StartNotice.cancelledText(FIVE).startsWith("9/29 05:00 "));
    }

    @Test
    public void theMessageDoesNotClaimFilmingWhileSomethingStopsTheCamera() {
        assertTrue(StartNotice.toast(null, false).startsWith("監視モードになりました"));
        String stopped = StartNotice.toast("高温のため一時停止中（冷却待ち）", false);
        assertTrue(stopped.contains("カメラを止めています: 高温"));
        assertFalse(stopped.contains("監視オフは解除"));
        assertTrue(StartNotice.toast(null, true).contains("監視オフは解除"));
    }
}
