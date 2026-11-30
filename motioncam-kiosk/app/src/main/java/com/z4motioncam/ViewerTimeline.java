package com.z4motioncam;

import java.util.List;

/** Builds the timeline answer of {@code /api/timeline}: for each camera {@code [start, dur, flags, name, size]}. */
final class ViewerTimeline {
    /** Entry flag bits (the screen's FLAG_CAM / FLAG_REC). */
    static final int FLAG_ON_CAMERA = 1;
    static final int FLAG_IN_PROGRESS = 4;

    private ViewerTimeline() {}

    /**
     * @param ids the cameras to include, in order
     * @param index recordings and recording state
     * @return JSON text {@code {"version":n,"now":ms,"cams":{"c1":[[...]],...}}}
     */
    static String json(ViewerIndex index, List<String> ids, long from, long to, long nowMs) {
        StringBuilder sb = new StringBuilder("{\"version\":").append(index.version()).append(",\"now\":").append(nowMs)
                .append(",\"cams\":{");
        for (int c = 0; c < ids.size(); c++) {
            String id = ids.get(c);
            if (c > 0) sb.append(',');
            sb.append('"').append(id).append("\":[");
            List<ViewerIndex.Rec> recs = index.recs(id);
            // The recording being written (the newest one while the camera says "recording") is marked.
            ViewerIndex.Rec newest = recs.isEmpty() ? null : recs.get(recs.size() - 1);
            boolean rec = index.recording(id);
            boolean first = true;
            for (ViewerIndex.Rec r : recs) {
                if (r.start >= to || r.end() <= from) continue;
                if (!first) sb.append(',');
                first = false;
                int flags = FLAG_ON_CAMERA | (rec && r == newest ? FLAG_IN_PROGRESS : 0);
                sb.append('[').append(r.start).append(',').append(r.dur).append(',').append(flags).append(',')
                        .append(HttpServer.jsonString(r.name)).append(',').append(r.size).append(']');
            }
            sb.append(']');
        }
        return sb.append("}}").toString();
    }
}
