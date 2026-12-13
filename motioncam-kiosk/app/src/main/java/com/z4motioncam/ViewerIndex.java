package com.z4motioncam;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/**
 * What the viewer knows about each camera: its recordings (name, start, length, size), its last status
 * and whether it answers. It is built from the cameras' own {@code /api/recordings} and {@code /api/status}
 * and kept in memory only (the app keeps no copy of recordings). Thread safe.
 */
final class ViewerIndex {
    static final int MAX_RECS_PER_CAM = 5000;
    /** Length assumed for a recording whose length the camera does not know (as in the screen). */
    static final long UNKNOWN_MS = 60_000L;

    static final class Rec {
        final String name;
        final long start;
        /** Milliseconds, -1 when unknown. */
        final long dur;
        final long size;

        Rec(String name, long start, long dur, long size) {
            this.name = name;
            this.start = start;
            this.dur = dur;
            this.size = size;
        }

        long end() {
            return start + (dur < 0 ? UNKNOWN_MS : dur);
        }
    }

    private static final class CamState {
        List<Rec> recs = new ArrayList<>();
        String sig = "";
        JSONObject status = new JSONObject();
        String conn = "unknown"; // unknown | ok | down
        long lastOk;
        String error = "";
        long statusAt;
        long recsAt;
    }

    private final Map<String, CamState> cams = new HashMap<>();
    private long version = 1;

    private CamState st(String id) {
        CamState s = cams.get(id);
        if (s == null) {
            s = new CamState();
            cams.put(id, s);
        }
        return s;
    }

    synchronized long version() {
        return version;
    }

    /** Forgets cameras that are no longer in the list. */
    synchronized void retain(List<String> ids) {
        if (cams.keySet().retainAll(ids)) version++;
    }

    /**
     * Parses the camera's recordings JSON ({@code [{"name","size","duration",...}]}); names that are not
     * recording names are ignored. Returns the list sorted by start time.
     */
    static List<Rec> parseRecordings(String json, TimeZone tz) throws JSONException {
        JSONArray arr = new JSONArray(json);
        ViewerNames.Parser parser = new ViewerNames.Parser(tz);
        List<Rec> out = new ArrayList<>();
        for (int i = 0; i < arr.length() && out.size() < MAX_RECS_PER_CAM; i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String name = o.optString("name", "");
            long start = parser.startMs(name);
            if (start < 0) continue;
            out.add(new Rec(name, start, o.optLong("duration", -1), Math.max(0, o.optLong("size", 0))));
        }
        Collections.sort(out, new Comparator<Rec>() {
            @Override
            public int compare(Rec a, Rec b) {
                return a.start != b.start ? (a.start < b.start ? -1 : 1) : a.name.compareTo(b.name);
            }
        });
        return out;
    }

    synchronized void setRecordings(String cam, List<Rec> recs, long nowMs) {
        CamState s = st(cam);
        StringBuilder sig = new StringBuilder();
        for (Rec r : recs) sig.append(r.name).append(':').append(r.size).append(':').append(r.dur).append(',');
        String sg = sig.toString();
        if (!sg.equals(s.sig)) {
            s.sig = sg;
            version++;
        }
        s.recs = new ArrayList<>(recs);
        s.recsAt = nowMs;
    }

    synchronized void setStatus(String cam, String json, long nowMs) throws JSONException {
        CamState s = st(cam);
        s.status = new JSONObject(json);
        s.conn = "ok";
        s.lastOk = nowMs;
        s.error = "";
        s.statusAt = nowMs;
    }

    synchronized void setDown(String cam, String error, long nowMs) {
        CamState s = st(cam);
        s.conn = "down";
        s.error = error == null ? "" : error;
        s.statusAt = nowMs;
    }

    synchronized List<Rec> recs(String cam) {
        CamState s = cams.get(cam);
        return s == null ? new ArrayList<Rec>() : new ArrayList<>(s.recs);
    }

    synchronized boolean recording(String cam) {
        CamState s = cams.get(cam);
        return s != null && "ok".equals(s.conn) && "recording".equals(s.status.optString("state"));
    }

    synchronized long statusAt(String cam) {
        CamState s = cams.get(cam);
        return s == null ? 0 : s.statusAt;
    }

    synchronized long recsAt(String cam) {
        CamState s = cams.get(cam);
        return s == null ? 0 : s.recsAt;
    }

    synchronized String conn(String cam) {
        CamState s = cams.get(cam);
        return s == null ? "unknown" : s.conn;
    }

    synchronized String error(String cam) {
        CamState s = cams.get(cam);
        return s == null ? "" : s.error;
    }

    synchronized long lastOk(String cam) {
        CamState s = cams.get(cam);
        return s == null ? 0 : s.lastOk;
    }

    /** The few status items the screen shows. */
    synchronized JSONObject pickedStatus(String cam) {
        JSONObject out = new JSONObject();
        CamState s = cams.get(cam);
        if (s == null) return out;
        for (String k : new String[] {"state", "battery", "tempC", "monitoring", "rotation", "mode", "time", "dailyRestart", "offCancelled", "lastStop"}) {
            if (s.status.has(k)) {
                try {
                    out.put(k, s.status.get(k));
                } catch (JSONException ignored) {
                    // cannot happen: the key is not null
                }
            }
        }
        return out;
    }

    synchronized int total() {
        int n = 0;
        for (CamState s : cams.values()) n += s.recs.size();
        return n;
    }
}
