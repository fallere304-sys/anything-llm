package com.z4motioncam;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Timer;
import java.util.TimeZone;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * The viewer inside the app: the same screen as the PC viewer (HTML/JS/CSS shared with
 * {@code xperia-z4-motion-camera/viewer}) served under {@code /viewer/}, plus the API it calls. It rides
 * on the app's existing HTTP (home network) and HTTPS (outside, password) servers: nothing here opens a
 * port or handles certificates.
 *
 * <p>Power: nothing runs until a page asks. The page asks only while it is visible; every request
 * wakes the index refresh (status every 10 s, recordings every poll interval), and the live picture
 * of a camera is one shared connection that exists only while somebody watches it. When the battery
 * temperature is high the viewer backs off first (see {@link #setThermal}).
 */
final class ViewerHandler {
    interface Assets {
        /** Bytes of a shared screen file ("index.html", "app.js", ...). */
        byte[] read(String name) throws IOException;
    }

    static final class Config {
        List<ViewerCameras.Cam> cams = new ArrayList<>();
        /** Minutes the cameras' clocks are ahead of UTC (Japan 540); this tablet's own camera uses its time zone. */
        int cameraTzMinutes = 540;
        int pollSec = 30;
        /** False in viewer-only mode: this tablet has no camera. */
        boolean cameraAvailable = true;
        byte[] secret = new byte[32];
        String externalHost = "";
        String ddnsDomain = "";
        boolean remoteEnabled;
        int remotePort;
        boolean allowLoopbackCameras; // tests only
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");
    static final String PREFIX = "/viewer";
    private static final int MAX_STREAMS_PER_CAM = 3;
    private static final long STATUS_EVERY_MS = 10_000L;
    private static final long LIVE_IDLE_END_MS = 20_000L;

    private final HttpServer.Backend backend;
    private final Config cfg;
    private final Assets assets;
    private final ViewerIndex index = new ViewerIndex();
    private final Map<String, CameraLink> links = new HashMap<>();
    private final Map<String, int[]> streams = new HashMap<>();
    private final Set<String> inFlight = new HashSet<>();
    private final Object bulkLock = new Object();
    private final Timer timer = new Timer("viewer-timer", true);
    private final ThreadPoolExecutor pool;
    private volatile ThermalPolicy.Level thermal = ThermalPolicy.Level.NORMAL;
    private volatile boolean closed;

    ViewerHandler(HttpServer.Backend backend, Config cfg, Assets assets) {
        this.backend = backend;
        this.cfg = cfg;
        this.assets = assets;
        pool = new ThreadPoolExecutor(3, 3, 20, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(), new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "viewer-poll");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            }
        });
        pool.allowCoreThreadTimeOut(true);
        List<String> ids = new ArrayList<>();
        for (ViewerCameras.Cam c : cfg.cams) {
            ids.add(c.id);
            links.put(c.id, c.self() ? new SelfLink(backend, cfg.cameraAvailable)
                    : new RemoteLink(c.host, c.port, timer, cfg.allowLoopbackCameras));
            streams.put(c.id, new int[1]);
        }
        index.retain(ids);
    }

    boolean handles(String path) {
        return path.equals(PREFIX) || path.startsWith(PREFIX + "/");
    }

    void setThermal(ThermalPolicy.Level level) {
        thermal = level;
    }

    void close() {
        closed = true;
        timer.cancel();
        pool.shutdownNow();
        for (CameraLink l : links.values()) l.close();
    }

    ViewerIndex index() {
        return index;
    }

    // ---------- request entry ----------

    void handle(HttpServer.Request req, OutputStream out, InetAddress client, boolean external) throws IOException {
        boolean head = "HEAD".equals(req.method);
        if (!ViewerAccess.hostOk(req.headers.get("host"), cfg.externalHost, cfg.ddnsDomain)) {
            send(out, 400, "text/plain; charset=utf-8", "Host が正しくありません\n".getBytes(UTF8), head);
            return;
        }
        if (!ViewerAccess.csrfOk(req.method, req.headers)) {
            send(out, 403, "text/plain; charset=utf-8", "forbidden\n".getBytes(UTF8), head);
            return;
        }
        boolean post = "POST".equals(req.method);
        if (!post && !"GET".equals(req.method) && !head) {
            send(out, 405, "text/plain", "method not allowed\n".getBytes(UTF8), head);
            return;
        }
        String path = req.path;
        if (path.equals(PREFIX)) {
            out.write(("HTTP/1.0 302 Found\r\nLocation: " + PREFIX + "/\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(UTF8));
            return;
        }
        String rest = path.substring(PREFIX.length()); // starts with "/"
        if (!rest.startsWith("/api/")) {
            if (post) send(out, 404, "text/plain", "not found\n".getBytes(UTF8), false);
            else serveAsset(rest, out, head);
            return;
        }
        String api = rest.substring("/api/".length());
        try {
            if (post) {
                if (req.body == null) {
                    send(out, 413, "text/plain", "request too large\n".getBytes(UTF8), false);
                } else {
                    handlePost(api, req, out);
                }
            } else {
                handleGet(api, req, out, client, external, head);
            }
        } catch (JSONException e) {
            sendJson(out, 400, errorJson("リクエストの内容が正しくありません"));
        }
    }

    private void serveAsset(String rest, OutputStream out, boolean head) throws IOException {
        String name = rest.equals("/") ? "index.html" : rest.substring(1);
        String type;
        if (name.equals("index.html")) type = "text/html; charset=utf-8";
        else if (name.equals("app.js") || name.equals("timeline.js")) type = "application/javascript; charset=utf-8";
        else if (name.equals("style.css")) type = "text/css; charset=utf-8";
        else {
            send(out, 404, "text/plain", "not found\n".getBytes(UTF8), head);
            return;
        }
        byte[] data;
        try {
            data = assets.read(name);
        } catch (IOException e) {
            send(out, 404, "text/plain", "not found\n".getBytes(UTF8), head);
            return;
        }
        send(out, 200, type, data, head);
    }

    private void handleGet(String api, HttpServer.Request req, OutputStream out, InetAddress client, boolean external,
                           boolean head) throws IOException {
        if (api.equals("state")) {
            kick();
            sendJson(out, 200, stateJson(client));
        } else if (api.equals("timeline")) {
            kick();
            timeline(req, out);
        } else if (api.startsWith("cam/")) {
            String[] p = api.split("/");
            if (p.length < 3) {
                send(out, 404, "text/plain", "not found\n".getBytes(UTF8), head);
                return;
            }
            ViewerCameras.Cam cam = ViewerCameras.find(cfg.cams, p[1]);
            CameraLink link = cam == null ? null : links.get(cam.id);
            if (link == null) {
                send(out, 404, "text/plain", "not found\n".getBytes(UTF8), head);
                return;
            }
            relay(cam, link, p, req, out, head);
        } else {
            send(out, 404, "text/plain", "not found\n".getBytes(UTF8), head);
        }
    }

    /** The only things relayed to a camera: a recording, a thumbnail, a snapshot and the live picture. */
    private void relay(ViewerCameras.Cam cam, CameraLink link, String[] p, HttpServer.Request req, OutputStream out,
                       boolean head) throws IOException {
        String what = p[2];
        try {
            if (what.equals("rec") && p.length == 4 && ViewerNames.validName(p[3])) {
                link.serveRec(p[3], req.headers.get("range"), out, head);
            } else if (what.equals("thumb") && p.length == 4 && ViewerNames.validName(p[3])) {
                link.serveThumb(p[3], out, head);
            } else if (what.equals("snapshot") && p.length == 3) {
                link.serveSnapshot(out, head);
            } else if (what.equals("live") && p.length == 3) {
                serveLive(cam, link, out, head);
            } else {
                send(out, 404, "text/plain", "not found\n".getBytes(UTF8), head);
            }
        } catch (IOException e) {
            // The camera did not answer (or the browser went away: then this write fails too, harmlessly).
            try {
                send(out, 502, "text/plain; charset=utf-8", ("カメラにつながりません: " + e.getMessage() + "\n").getBytes(UTF8), head);
            } catch (IOException gone) {
                // the browser went away
            }
        }
    }

    private void serveLive(ViewerCameras.Cam cam, CameraLink link, OutputStream out, boolean head) throws IOException {
        if (thermal.ordinal() >= ThermalPolicy.Level.HOT.ordinal()) {
            send(out, 503, "text/plain; charset=utf-8", "本体が高温のため、ライブ映像を一時的に止めています\n".getBytes(UTF8), head);
            return;
        }
        int[] n = streams.get(cam.id);
        synchronized (n) {
            if (n[0] >= MAX_STREAMS_PER_CAM) {
                send(out, 503, "text/plain; charset=utf-8", "同時に見られるライブ映像は1台につき3本までです\n".getBytes(UTF8), head);
                return;
            }
            n[0]++;
        }
        FrameHub hub = null;
        try {
            hub = link.liveAcquire();
            out.write(("HTTP/1.0 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=frame\r\n"
                    + "Cache-Control: no-cache, no-store\r\nPragma: no-cache\r\nConnection: close\r\n\r\n").getBytes(UTF8));
            out.flush();
            if (head) return;
            long seq = -1;
            long lastFrame = System.currentTimeMillis();
            while (!closed) {
                FrameHub.Frame f = hub.await(seq, 5000);
                if (f == null) {
                    // No picture for a while (camera off or unreachable): end, so the page retries cleanly.
                    if (System.currentTimeMillis() - lastFrame > LIVE_IDLE_END_MS) break;
                    continue;
                }
                lastFrame = System.currentTimeMillis();
                seq = f.seq;
                out.write(("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + f.jpeg.length + "\r\n\r\n").getBytes(UTF8));
                out.write(f.jpeg);
                out.write("\r\n".getBytes(UTF8));
                out.flush();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (hub != null) link.liveRelease();
            synchronized (n) {
                n[0]--;
            }
        }
    }

    // ---------- state and timeline ----------

    private String stateJson(InetAddress client) {
        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder("{\"now\":").append(now).append(",\"version\":").append(index.version()).append(",\"cameras\":[");
        int recsTotal = 0;
        for (int i = 0; i < cfg.cams.size(); i++) {
            ViewerCameras.Cam c = cfg.cams.get(i);
            CameraLink l = links.get(c.id);
            if (i > 0) sb.append(',');
            int recs = index.recs(c.id).size();
            recsTotal += recs;
            sb.append("{\"id\":").append(HttpServer.jsonString(c.id)).append(",\"name\":").append(HttpServer.jsonString(c.name))
                    .append(",\"conn\":\"").append(index.conn(c.id)).append("\",\"lastOk\":").append(index.lastOk(c.id))
                    .append(",\"error\":").append(HttpServer.jsonString(index.error(c.id)))
                    .append(",\"status\":").append(index.pickedStatus(c.id))
                    .append(",\"viewers\":").append(l.liveClients()).append(",\"liveConnected\":").append(l.liveConnected())
                    .append(",\"recs\":").append(recs).append('}');
        }
        sb.append("],\"lan\":").append(NetUtil.isLocalAddress(client)).append(",\"firstRun\":false")
                .append(",\"platform\":\"android\",\"settingsUrl\":\"/\"")
                .append(",\"archive\":{\"enabled\":false,\"supported\":false,\"count\":0,\"bytes\":0}")
                .append(",\"cache\":{\"count\":0,\"bytes\":0}")
                .append(",\"indexed\":{\"total\":").append(recsTotal).append(",\"onCamera\":").append(recsTotal).append('}')
                .append(",\"external\":{\"enabled\":").append(cfg.remoteEnabled).append(",\"domain\":")
                .append(HttpServer.jsonString(cfg.ddnsDomain.isEmpty() ? cfg.externalHost : cfg.ddnsDomain + ".duckdns.org"))
                .append(",\"port\":").append(cfg.remotePort).append('}')
                .append(",\"needsLogin\":false,\"camOffset\":").append(cfg.cameraTzMinutes).append(",\"maxViewers\":")
                .append(MAX_STREAMS_PER_CAM).append(",\"lanPassword\":false");
        String notice = thermalNotice();
        if (notice != null) sb.append(",\"notice\":").append(HttpServer.jsonString(notice));
        return sb.append('}').toString();
    }

    private String thermalNotice() {
        switch (thermal) {
            case HOT:
            case CRITICAL: return "本体が高温のためライブを停止中";
            case WARM: return "本体が温かいため更新を間引き中";
            default: return null;
        }
    }

    private void timeline(HttpServer.Request req, OutputStream out) throws IOException {
        long from;
        long to;
        try {
            from = Long.parseLong(req.query.get("from"));
            to = Long.parseLong(req.query.get("to"));
        } catch (RuntimeException e) {
            sendJson(out, 400, errorJson("期間が正しくありません"));
            return;
        }
        if (to <= from || to - from > 400L * 24 * 3600 * 1000) {
            sendJson(out, 400, errorJson("期間が正しくありません"));
            return;
        }
        List<String> ids = new ArrayList<>();
        String q = req.query.get("cams");
        if (q != null) {
            for (String id : q.split(",")) {
                if (ViewerCameras.find(cfg.cams, id.trim()) != null) ids.add(id.trim());
            }
        }
        if (ids.isEmpty()) {
            for (ViewerCameras.Cam c : cfg.cams) ids.add(c.id);
        }
        sendJson(out, 200, ViewerTimeline.json(index, ids, from, to, System.currentTimeMillis()));
    }

    // ---------- index refresh (only while a page asks) ----------

    private int slowdown() {
        switch (thermal) {
            case NORMAL: return 1;
            case WARM: return 2;
            default: return 4;
        }
    }

    /** Starts a background refresh of every camera whose data is old. Called by the page's own requests. */
    void kick() {
        long now = System.currentTimeMillis();
        for (final ViewerCameras.Cam c : cfg.cams) {
            if (now - index.statusAt(c.id) < STATUS_EVERY_MS * slowdown()) continue;
            synchronized (inFlight) {
                if (closed || !inFlight.add(c.id)) continue;
            }
            try {
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            refresh(c, false);
                        } finally {
                            synchronized (inFlight) {
                                inFlight.remove(c.id);
                            }
                        }
                    }
                });
            } catch (RuntimeException rejected) {
                synchronized (inFlight) {
                    inFlight.remove(c.id);
                }
            }
        }
    }

    /** Fetches status (and recordings when due, or when {@code force}); a failure marks the camera as not answering. */
    boolean refresh(ViewerCameras.Cam c, boolean force) {
        CameraLink l = links.get(c.id);
        long now = System.currentTimeMillis();
        try {
            index.setStatus(c.id, l.statusJson(), now);
            if (force || now - index.recsAt(c.id) >= cfg.pollSec * 1000L * slowdown()) {
                TimeZone tz = c.self() ? TimeZone.getDefault() : ViewerNames.fixedZone(cfg.cameraTzMinutes);
                index.setRecordings(c.id, ViewerIndex.parseRecordings(l.recordingsJson(), tz), now);
            }
            return true;
        } catch (IOException | JSONException | RuntimeException e) {
            index.setDown(c.id, e.getMessage(), now);
            return false;
        }
    }

    // ---------- changes (POST) ----------

    private void handlePost(String api, HttpServer.Request req, OutputStream out) throws IOException, JSONException {
        JSONObject body = req.body.length == 0 ? new JSONObject() : new JSONObject(new String(req.body, UTF8));
        if (api.equals("login") || api.equals("logout")) {
            sendJson(out, 200, "{\"ok\":true}"); // the app's own password dialog does the signing in
        } else if (api.equals("prefetch")) {
            sendJson(out, 200, "{\"ok\":true}"); // no read-ahead cache in the app
        } else if (api.startsWith("cam/") && api.endsWith("/monitoring")) {
            String[] p = api.split("/");
            ViewerCameras.Cam cam = p.length == 3 ? ViewerCameras.find(cfg.cams, p[1]) : null;
            if (cam == null || !body.has("on")) {
                sendJson(out, 404, errorJson("カメラが見つかりません"));
                return;
            }
            try {
                links.get(cam.id).setMonitoring(body.getBoolean("on"), body.optString("pin", ""));
                sendJson(out, 200, "{\"ok\":true}");
            } catch (PinException e) {
                // The camera's reason is passed on as it is (pin_required / pin_wrong / pin_locked); the PIN itself is never kept or logged.
                sendJson(out, e.http, "{\"ok\":false,\"error\":\"" + e.code + "\"}");
            } catch (IOException e) {
                sendJson(out, 502, errorJson("カメラにつながりません: " + e.getMessage()));
            }
        } else if (api.equals("bulk/preview")) {
            bulkPreview(body, out);
        } else if (api.equals("bulk/delete")) {
            bulkDelete(body, out);
        } else {
            send(out, 404, "text/plain", "not found\n".getBytes(UTF8), false);
        }
    }

    private static ViewerBulk.Request bulkRequest(JSONObject b) throws JSONException {
        ViewerBulk.Request q = new ViewerBulk.Request();
        q.from = b.getLong("from");
        q.to = b.getLong("to");
        q.scope = b.optString("scope", ViewerBulk.SCOPE_CAMERA);
        JSONArray cams = b.optJSONArray("cams");
        for (int i = 0; cams != null && i < cams.length(); i++) q.cams.add(cams.getString(i));
        return q;
    }

    private Set<String> knownIds() {
        Set<String> ids = new HashSet<>();
        for (ViewerCameras.Cam c : cfg.cams) ids.add(c.id);
        return ids;
    }

    private ViewerBulk.Selection select(ViewerBulk.Request q) {
        Map<String, List<ViewerIndex.Rec>> recs = new HashMap<>();
        Set<String> recording = new HashSet<>();
        for (ViewerCameras.Cam c : cfg.cams) {
            recs.put(c.id, index.recs(c.id));
            if (index.recording(c.id)) recording.add(c.id);
        }
        return ViewerBulk.select(q, recs, recording, knownIds());
    }

    /** Fresh data for the cameras of a request; returns the name of a camera that does not answer, or null. */
    private String refreshFor(ViewerBulk.Request q, boolean force) {
        for (String id : q.cams) {
            ViewerCameras.Cam c = ViewerCameras.find(cfg.cams, id);
            if (c == null) continue;
            boolean stale = System.currentTimeMillis() - index.recsAt(id) > 15_000L;
            if ((force || stale) && !refresh(c, true)) return c.name;
        }
        return null;
    }

    private void bulkPreview(JSONObject b, OutputStream out) throws IOException, JSONException {
        ViewerBulk.Request q = bulkRequest(b);
        synchronized (bulkLock) {
            String down = refreshFor(q, false);
            ViewerBulk.Selection s = select(q);
            if (s.error != null) {
                sendJson(out, 400, errorJson(s.error));
                return;
            }
            if (down != null) {
                sendJson(out, 409, errorJson("カメラ「" + down + "」につながらないため、対象を確認できません"));
                return;
            }
            String token = ViewerBulk.token(cfg.secret, q, s, System.currentTimeMillis() / 1000);
            sendJson(out, 200, "{\"count\":" + s.targets.size() + ",\"camCount\":" + s.targets.size() + ",\"camBytes\":" + s.bytes
                    + ",\"pcCount\":0,\"pcBytes\":0,\"protected\":" + s.protectedCount + ",\"token\":\"" + token + "\"}");
        }
    }

    private void bulkDelete(JSONObject b, OutputStream out) throws IOException, JSONException {
        ViewerBulk.Request q = bulkRequest(b);
        String token = b.optString("token", "");
        synchronized (bulkLock) {
            String down = refreshFor(q, true); // the list is read again now, never trusted from the preview
            ViewerBulk.Selection s = select(q);
            if (s.error != null) {
                sendJson(out, 400, errorJson(s.error));
                return;
            }
            if (down != null) {
                sendJson(out, 409, errorJson("カメラ「" + down + "」につながらないため、削除しません"));
                return;
            }
            if (!ViewerBulk.verify(cfg.secret, q, s, token, System.currentTimeMillis() / 1000)) {
                sendJson(out, 409, errorJson("内容が変わったか、確認の期限が切れました。もう一度「対象を確認」から行ってください"));
                return;
            }
            Map<String, List<String>> byCam = new HashMap<>();
            for (ViewerBulk.Target t : s.targets) {
                List<String> l = byCam.get(t.cam);
                if (l == null) {
                    l = new ArrayList<>();
                    byCam.put(t.cam, l);
                }
                l.add(t.rec.name);
            }
            for (Map.Entry<String, List<String>> e : byCam.entrySet()) {
                try {
                    links.get(e.getKey()).delete(e.getValue());
                } catch (IOException ex) {
                    // counted below from what is really gone
                }
            }
            // What is really gone is read back from the cameras.
            for (String id : byCam.keySet()) refresh(ViewerCameras.find(cfg.cams, id), true);
            int still = 0;
            for (ViewerBulk.Target t : s.targets) {
                for (ViewerIndex.Rec r : index.recs(t.cam)) {
                    if (r.name.equals(t.rec.name)) still++;
                }
            }
            int failed = still;
            int deleted = s.targets.size() - still;
            sendJson(out, 200, "{\"deletedCamera\":" + deleted + ",\"failedCamera\":" + failed + ",\"deletedPc\":0,\"failedPc\":0}");
        }
    }

    // ---------- responses ----------

    private static String errorJson(String message) {
        return "{\"error\":" + HttpServer.jsonString(message) + "}";
    }

    private void sendJson(OutputStream out, int code, String json) throws IOException {
        send(out, code, "application/json; charset=utf-8", json.getBytes(UTF8), false);
    }

    private static void send(OutputStream out, int code, String type, byte[] body, boolean head) throws IOException {
        String h = "HTTP/1.0 " + code + " " + HttpServer.reason(code) + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-cache\r\n"
                + "X-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\nX-Frame-Options: DENY\r\n"
                + "Content-Security-Policy: default-src 'self'; img-src 'self' data: blob:; media-src 'self' blob:; "
                + "style-src 'self' 'unsafe-inline'; frame-ancestors 'none'\r\n"
                + "Connection: close\r\n\r\n";
        out.write(h.getBytes(UTF8));
        if (!head) out.write(body);
    }
}
