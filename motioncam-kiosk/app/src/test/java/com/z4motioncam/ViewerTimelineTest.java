package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class ViewerTimelineTest {
    private static final TimeZone JST = ViewerNames.fixedZone(540);

    @Test
    public void nameTimeIsInTheCamerasClock() {
        ViewerNames.Parser p = new ViewerNames.Parser(JST);
        // 2026-01-01 12:00:00 JST = 03:00:00 UTC
        assertEquals(java.util.Date.UTC(126, 0, 1, 3, 0, 0), p.startMs("20260101_120000.mp4"));
        assertEquals(p.startMs("20260101_120000.mp4"), p.startMs("20260101_120000_2.mp4"));
        assertEquals(-1, p.startMs("20261301_120000.mp4")); // month 13
        assertEquals(-1, p.startMs("../etc/passwd"));
        assertEquals(-1, p.startMs("20260101_120000.mp4.part"));
        assertEquals(-1, p.startMs(null));
    }

    @Test
    public void parsesTheCamerasRecordingList() throws Exception {
        String json = "[{\"name\":\"20260101_120100.mp4\",\"size\":2000,\"duration\":30000,\"modified\":1},"
                + "{\"name\":\"20260101_120000.mp4\",\"size\":1000,\"duration\":-1,\"modified\":1},"
                + "{\"name\":\"evil/../x.mp4\",\"size\":5,\"duration\":1},{\"size\":5}]";
        List<ViewerIndex.Rec> recs = ViewerIndex.parseRecordings(json, JST);
        assertEquals(2, recs.size()); // names that are not recording names are dropped
        assertEquals("20260101_120000.mp4", recs.get(0).name); // sorted by start time
        assertEquals(-1, recs.get(0).dur);
        assertEquals(60_000L, recs.get(0).end() - recs.get(0).start); // unknown length is drawn as 60 s
        assertEquals(30_000L, recs.get(1).dur);
    }

    private ViewerIndex index() throws Exception {
        ViewerIndex ix = new ViewerIndex();
        ix.setStatus("c1", "{\"state\":\"recording\",\"battery\":80,\"tempC\":31.5,\"monitoring\":true,\"rotation\":90,\"secret\":\"x\"}", 5);
        ix.setRecordings("c1", Arrays.asList(new ViewerIndex.Rec("a.mp4", 1000, 10_000, 100), new ViewerIndex.Rec("b.mp4", 20_000, 5000, 50),
                new ViewerIndex.Rec("c.mp4", 90_000, 5000, 50)), 5);
        ix.setStatus("c2", "{\"state\":\"watching\"}", 5);
        ix.setRecordings("c2", new ArrayList<ViewerIndex.Rec>(), 5);
        return ix;
    }

    @Test
    public void timelineListsOnlyWhatOverlapsTheRange() throws Exception {
        ViewerIndex ix = index();
        JSONObject o = new JSONObject(ViewerTimeline.json(ix, Arrays.asList("c1", "c2"), 15_000, 60_000, 777));
        assertEquals(777, o.getLong("now"));
        JSONArray c1 = o.getJSONObject("cams").getJSONArray("c1");
        assertEquals(1, c1.length());
        assertEquals("b.mp4", c1.getJSONArray(0).getString(3));
        assertEquals(20_000, c1.getJSONArray(0).getLong(0));
        assertEquals(5000, c1.getJSONArray(0).getLong(1));
        assertEquals(50, c1.getJSONArray(0).getLong(4));
        assertEquals(0, o.getJSONObject("cams").getJSONArray("c2").length());
        // a recording that started before the range but is still running in it is included
        JSONObject o2 = new JSONObject(ViewerTimeline.json(ix, Arrays.asList("c1"), 5000, 6000, 1));
        assertEquals("a.mp4", o2.getJSONObject("cams").getJSONArray("c1").getJSONArray(0).getString(3));
    }

    @Test
    public void onlyTheNewestRecordingOfARecordingCameraIsMarkedInProgress() throws Exception {
        ViewerIndex ix = index();
        JSONArray c1 = new JSONObject(ViewerTimeline.json(ix, Arrays.asList("c1"), 0, 200_000, 1)).getJSONObject("cams").getJSONArray("c1");
        assertEquals(1, c1.getJSONArray(0).getInt(2));
        assertEquals(1, c1.getJSONArray(1).getInt(2));
        assertEquals(1 | ViewerTimeline.FLAG_IN_PROGRESS, c1.getJSONArray(2).getInt(2));
        ix.setStatus("c1", "{\"state\":\"watching\"}", 6);
        JSONArray after = new JSONObject(ViewerTimeline.json(ix, Arrays.asList("c1"), 0, 200_000, 1)).getJSONObject("cams").getJSONArray("c1");
        assertEquals(1, after.getJSONArray(2).getInt(2));
    }

    @Test
    public void statusShowsOnlyTheItemsTheScreenNeeds() throws Exception {
        JSONObject st = index().pickedStatus("c1");
        assertEquals(80, st.getInt("battery"));
        assertEquals(90, st.getInt("rotation"));
        assertFalse(st.has("secret"));
    }

    @Test
    public void versionChangesOnlyWhenTheListChanges() throws Exception {
        ViewerIndex ix = index();
        long v = ix.version();
        ix.setRecordings("c1", ix.recs("c1"), 10);
        assertEquals(v, ix.version());
        List<ViewerIndex.Rec> more = ix.recs("c1");
        more.add(new ViewerIndex.Rec("d.mp4", 99_000, 1000, 1));
        ix.setRecordings("c1", more, 11);
        assertTrue(ix.version() > v);
    }

    @Test
    public void downCameraKeepsItsLastIndexAndSaysWhy() throws Exception {
        ViewerIndex ix = index();
        ix.setDown("c1", "timeout", 50);
        assertEquals("down", ix.conn("c1"));
        assertEquals("timeout", ix.error("c1"));
        assertEquals(3, ix.recs("c1").size()); // the bars stay while the camera is away
        assertFalse(ix.recording("c1"));        // a camera that does not answer is not "recording" for protection purposes
        ix.setStatus("c1", "{\"state\":\"watching\"}", 60);
        assertEquals("ok", ix.conn("c1"));
        assertEquals(5, ix.lastOk("c1") == 60 ? 5 : 0);
    }
}
