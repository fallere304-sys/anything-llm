package com.z4motioncam;

import java.nio.charset.Charset;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Bulk delete by range: the preview lists what would go (count, size) and hands out a token that is an
 * HMAC over the range, the cameras, the scope, the count, the total size and the list of names. At
 * execution the selection is made again from fresh data and the token must match exactly: if anything
 * changed in between (a recording finished, the storage rotation removed one), nothing is deleted.
 * The recording being written is never selected. Pure logic, no I/O.
 */
final class ViewerBulk {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    /** A preview is valid for this long. */
    static final long TOKEN_TTL_SEC = 600;
    static final String SCOPE_CAMERA = "camera";

    static final class Request {
        long from;
        long to;
        List<String> cams = new ArrayList<>();
        String scope = SCOPE_CAMERA;
    }

    static final class Target {
        final String cam;
        final ViewerIndex.Rec rec;

        Target(String cam, ViewerIndex.Rec rec) {
            this.cam = cam;
            this.rec = rec;
        }
    }

    static final class Selection {
        final List<Target> targets = new ArrayList<>();
        long bytes;
        /** Recordings left out because the camera is writing them. */
        int protectedCount;
        String error;
    }

    private ViewerBulk() {}

    /**
     * Selects the recordings that started in [from, to) on the chosen cameras.
     *
     * @param recsByCam recordings per camera, sorted by start
     * @param recordingCams cameras that are recording right now (their newest recording is protected)
     * @param known the cameras in the list
     */
    static Selection select(Request q, Map<String, List<ViewerIndex.Rec>> recsByCam, Set<String> recordingCams, Set<String> known) {
        Selection s = new Selection();
        if (q.to <= q.from) {
            s.error = "期間が正しくありません";
            return s;
        }
        if (!SCOPE_CAMERA.equals(q.scope)) {
            s.error = "この端末は録画を保存しないため、削除できるのはカメラ上の録画だけです";
            return s;
        }
        List<String> cams = new ArrayList<>();
        for (String c : q.cams) {
            if (known.contains(c) && !cams.contains(c)) cams.add(c);
        }
        if (cams.isEmpty()) {
            s.error = "カメラを選んでください";
            return s;
        }
        Collections.sort(cams);
        for (String cam : cams) {
            List<ViewerIndex.Rec> recs = recsByCam.get(cam);
            if (recs == null || recs.isEmpty()) continue;
            ViewerIndex.Rec newest = recs.get(recs.size() - 1);
            for (ViewerIndex.Rec r : recs) {
                if (r.start < q.from || r.start >= q.to) continue;
                if (recordingCams.contains(cam) && r == newest) {
                    s.protectedCount++;
                    continue;
                }
                s.targets.add(new Target(cam, r));
                s.bytes += r.size;
            }
        }
        return s;
    }

    /** Token for a selection: {@code ts.hex(HMAC-SHA256)}. */
    static String token(byte[] secret, Request q, Selection s, long tsSec) {
        List<String> cams = new ArrayList<>(q.cams);
        Collections.sort(cams);
        StringBuilder names = new StringBuilder();
        for (Target t : s.targets) names.append(t.cam).append('/').append(t.rec.name).append('\n');
        try {
            String digest = PasswordHash.hex(MessageDigest.getInstance("SHA-256").digest(names.toString().getBytes(UTF8)));
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            String msg = String.format(Locale.US, "bulk|%d|%d|%s|%s|%d|%d|%s|%d", q.from, q.to, join(cams), q.scope,
                    s.targets.size(), s.bytes, digest, tsSec);
            return tsSec + "." + PasswordHash.hex(mac.doFinal(msg.getBytes(UTF8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** True when {@code token} was issued for exactly this request and selection, and is not too old. */
    static boolean verify(byte[] secret, Request q, Selection s, String token, long nowSec) {
        if (token == null) return false;
        int dot = token.indexOf('.');
        if (dot <= 0) return false;
        long ts;
        try {
            ts = Long.parseLong(token.substring(0, dot));
        } catch (NumberFormatException e) {
            return false;
        }
        if (nowSec - ts > TOKEN_TTL_SEC || ts - nowSec > 60) return false;
        return MessageDigest.isEqual(token(secret, q, s, ts).getBytes(UTF8), token.getBytes(UTF8));
    }

    private static String join(List<String> l) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < l.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(l.get(i));
        }
        return sb.toString();
    }
}
