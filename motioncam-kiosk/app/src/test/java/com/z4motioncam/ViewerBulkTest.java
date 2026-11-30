package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

public class ViewerBulkTest {
    private final byte[] secret = new byte[32];

    private static ViewerIndex.Rec rec(String n, long start, long size) {
        return new ViewerIndex.Rec(n, start, 10_000, size);
    }

    private Map<String, List<ViewerIndex.Rec>> data() {
        Map<String, List<ViewerIndex.Rec>> m = new HashMap<>();
        m.put("c1", Arrays.asList(rec("a", 1000, 100), rec("b", 2000, 200), rec("c", 3000, 300)));
        m.put("c2", Arrays.asList(rec("d", 1500, 10), rec("e", 2500, 20)));
        return m;
    }

    private static Set<String> set(String... s) {
        return new HashSet<>(Arrays.asList(s));
    }

    private static ViewerBulk.Request req(long from, long to, String... cams) {
        ViewerBulk.Request q = new ViewerBulk.Request();
        q.from = from;
        q.to = to;
        q.cams = new ArrayList<>(Arrays.asList(cams));
        return q;
    }

    @Test
    public void selectsWhatStartedInTheRangeOnTheChosenCameras() {
        ViewerBulk.Selection s = ViewerBulk.select(req(1500, 3000, "c1", "c2"), data(), set(), set("c1", "c2"));
        assertNull(s.error);
        assertEquals(3, s.targets.size()); // b (2000), d (1500), e (2500); the end is exclusive
        assertEquals(200 + 10 + 20, s.bytes);
        ViewerBulk.Selection one = ViewerBulk.select(req(0, 9999, "c2"), data(), set(), set("c1", "c2"));
        assertEquals(2, one.targets.size());
    }

    @Test
    public void theRecordingBeingWrittenIsNeverSelected() {
        ViewerBulk.Selection s = ViewerBulk.select(req(0, 9999, "c1", "c2"), data(), set("c1"), set("c1", "c2"));
        assertEquals(1, s.protectedCount);
        assertEquals(4, s.targets.size());
        for (ViewerBulk.Target t : s.targets) assertFalse(t.cam.equals("c1") && t.rec.name.equals("c"));
    }

    @Test
    public void badRequestsAreRefused() {
        assertNotNull(ViewerBulk.select(req(5, 5, "c1"), data(), set(), set("c1")).error);
        assertNotNull(ViewerBulk.select(req(0, 9, "zzz"), data(), set(), set("c1")).error);
        ViewerBulk.Request q = req(0, 9, "c1");
        q.scope = "pc";
        assertNotNull(ViewerBulk.select(q, data(), set(), set("c1")).error); // the app keeps no copies
    }

    @Test
    public void tokenOfTheSameSelectionVerifies() {
        ViewerBulk.Request q = req(0, 9999, "c2", "c1");
        ViewerBulk.Selection s = ViewerBulk.select(q, data(), set(), set("c1", "c2"));
        String t = ViewerBulk.token(secret, q, s, 1000);
        assertTrue(ViewerBulk.verify(secret, q, s, t, 1000));
        assertTrue(ViewerBulk.verify(secret, req(0, 9999, "c1", "c2"), s, t, 1100)); // order of cameras does not matter
    }

    @Test
    public void tokenIsBoundToRangeCamerasScopeCountSizeAndNames() {
        ViewerBulk.Request q = req(0, 9999, "c1", "c2");
        ViewerBulk.Selection s = ViewerBulk.select(q, data(), set(), set("c1", "c2"));
        String t = ViewerBulk.token(secret, q, s, 1000);
        assertFalse("range", ViewerBulk.verify(secret, req(0, 9998, "c1", "c2"), s, t, 1000));
        assertFalse("range start", ViewerBulk.verify(secret, req(1, 9999, "c1", "c2"), s, t, 1000));
        assertFalse("cameras", ViewerBulk.verify(secret, req(0, 9999, "c1"), s, t, 1000));
        ViewerBulk.Request other = req(0, 9999, "c1", "c2");
        other.scope = "both";
        assertFalse("scope", ViewerBulk.verify(secret, other, s, t, 1000));
        byte[] other2 = new byte[32];
        other2[0] = 1;
        assertFalse("secret", ViewerBulk.verify(other2, q, s, t, 1000));
        assertFalse("garbage", ViewerBulk.verify(secret, q, s, "1000.00", 1000));
        assertFalse("none", ViewerBulk.verify(secret, q, s, null, 1000));
        assertFalse("no dot", ViewerBulk.verify(secret, q, s, "abc", 1000));
    }

    @Test
    public void ifTheListChangedBetweenPreviewAndDeleteNothingMatches() {
        ViewerBulk.Request q = req(0, 9999, "c1", "c2");
        ViewerBulk.Selection before = ViewerBulk.select(q, data(), set(), set("c1", "c2"));
        String t = ViewerBulk.token(secret, q, before, 1000);
        // a recording is removed meanwhile (storage rotation / another viewer)
        Map<String, List<ViewerIndex.Rec>> d = data();
        d.put("c1", Arrays.asList(rec("b", 2000, 200), rec("c", 3000, 300)));
        assertFalse(ViewerBulk.verify(secret, q, ViewerBulk.select(q, d, set(), set("c1", "c2")), t, 1001));
        // one gets a different size (still being copied/written)
        d = data();
        d.put("c2", Arrays.asList(rec("d", 1500, 10), rec("e", 2500, 21)));
        assertFalse(ViewerBulk.verify(secret, q, ViewerBulk.select(q, d, set(), set("c1", "c2")), t, 1001));
        // same count and size but other names
        d = data();
        d.put("c2", Arrays.asList(rec("x", 1500, 10), rec("e", 2500, 20)));
        assertFalse(ViewerBulk.verify(secret, q, ViewerBulk.select(q, d, set(), set("c1", "c2")), t, 1001));
        // the camera started recording: its newest one drops out of the selection
        assertFalse(ViewerBulk.verify(secret, q, ViewerBulk.select(q, data(), set("c1"), set("c1", "c2")), t, 1001));
        // unchanged: still fine
        assertTrue(ViewerBulk.verify(secret, q, ViewerBulk.select(q, data(), set(), set("c1", "c2")), t, 1001));
    }

    @Test
    public void tokenExpiresAfterTenMinutes() {
        ViewerBulk.Request q = req(0, 9999, "c1");
        ViewerBulk.Selection s = ViewerBulk.select(q, data(), set(), set("c1"));
        String t = ViewerBulk.token(secret, q, s, 1000);
        assertTrue(ViewerBulk.verify(secret, q, s, t, 1000 + ViewerBulk.TOKEN_TTL_SEC));
        assertFalse(ViewerBulk.verify(secret, q, s, t, 1000 + ViewerBulk.TOKEN_TTL_SEC + 1));
        assertFalse(ViewerBulk.verify(secret, q, s, t, 900)); // from the future
    }

    @Test
    public void forgedTimestampDoesNotHelp() {
        ViewerBulk.Request q = req(0, 9999, "c1");
        ViewerBulk.Selection s = ViewerBulk.select(q, data(), set(), set("c1"));
        String t = ViewerBulk.token(secret, q, s, 1000);
        String forged = "5000" + t.substring(t.indexOf('.'));
        assertFalse(ViewerBulk.verify(secret, q, s, forged, 5000));
    }
}
