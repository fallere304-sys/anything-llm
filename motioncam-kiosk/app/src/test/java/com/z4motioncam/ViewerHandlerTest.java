package com.z4motioncam;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The viewer end to end: a real {@link HttpServer} plays the other camera (the app's own camera API), the
 * tablet's own camera is a second backend, and the viewer is served on a third server like the app does.
 */
public class ViewerHandlerTest {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final File STATIC = new File("../xperia-z4-motion-camera/viewer/internal/web/static");

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** A camera: a recordings folder, a live hub, the app's HTTP API. */
    private static final class Cam implements HttpServer.Backend {
        RecordingStore store;
        final FrameHub hub = new FrameHub();
        volatile boolean monitoring = true;
        volatile String state = "watching";
        volatile String pin; // kiosk PIN, null = kiosk off
        volatile int gateOverride = -1;
        final AtomicInteger pinChecks = new AtomicInteger();
        String password = "";
        HttpServer server;
        volatile int maxLiveClients;
        volatile boolean feeding = true;
        Thread feeder;

        @Override public byte[] indexHtml() { return "<html>cam</html>".getBytes(UTF8); }
        @Override public String statusJson() {
            return "{\"state\":\"" + state + "\",\"battery\":77,\"tempC\":30.5,\"monitoring\":" + monitoring + ",\"rotation\":0,\"mode\":\"motion\",\"x\":1}";
        }
        @Override public RecordingStore store() { return store; }
        @Override public FrameHub frames() { return hub; }
        @Override public String password() { return password; }
        @Override public String uptimeJson() { return "{}"; }
        @Override public boolean monitoring() { return monitoring; }
        @Override public void setMonitoring(boolean on) { monitoring = on; }
        @Override public int checkMonitoringPin(String given) {
            pinChecks.incrementAndGet();
            if (gateOverride >= 0) return gateOverride;
            if (pin == null) return 0;
            if (given == null || given.isEmpty()) return 1;
            return pin.equals(given) ? 0 : 2;
        }
        @Override public String settingsJson() { return "{\"groups\":[]}"; }
        @Override public String updateSettings(Map<String, String> changes) { return null; }
        @Override public String updateJson() { return "{}"; }
        @Override public String updateAction(String action) { return null; }
        @Override public UpdatePush.Result acceptUpdate(String code, InputStream body, long length) { return UpdatePush.Result.fail(403, "no"); }
    }

    private Cam remoteCam;
    private Cam selfCam;
    private HttpServer viewerServer;
    private ViewerHandler handler;
    private final byte[] video = new byte[5000];
    private String remoteNewest;

    private static String name(long ms, TimeZone tz) {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US);
        f.setTimeZone(tz);
        return f.format(new Date(ms)) + ".mp4";
    }

    private Cam newCam(String sub, long... agesMs) throws IOException {
        final Cam c = new Cam();
        File dir = tmp.newFolder(sub);
        TimeZone tz = sub.equals("remote") ? ViewerNames.fixedZone(540) : TimeZone.getDefault();
        long now = System.currentTimeMillis();
        for (long age : agesMs) {
            FileOutputStream o = new FileOutputStream(new File(dir, name(now - age, tz)));
            o.write(video);
            o.close();
        }
        c.store = new RecordingStore(dir, 0);
        c.store.setThumbMaker(new RecordingStore.ThumbMaker() {
            @Override public boolean make(File v, File out) {
                try {
                    FileOutputStream o = new FileOutputStream(out);
                    o.write(new byte[] {(byte) 0xFF, (byte) 0xD8, 5, 5, (byte) 0xFF, (byte) 0xD9});
                    o.close();
                    return true;
                } catch (IOException e) {
                    return false;
                }
            }
        });
        c.server = new HttpServer(0, c, null, true, false);
        c.server.start();
        c.feeder = new Thread(new Runnable() {
            @Override public void run() {
                byte seq = 0;
                while (c.feeding) {
                    c.maxLiveClients = Math.max(c.maxLiveClients, c.hub.clients());
                    if (c.hub.isWanted(System.currentTimeMillis())) c.hub.publish(new byte[] {(byte) 0xFF, (byte) 0xD8, seq++, (byte) 0xFF, (byte) 0xD9});
                    try { Thread.sleep(25); } catch (InterruptedException e) { return; }
                }
            }
        }, "test-camera-feed");
        c.feeder.setDaemon(true);
        c.feeder.start();
        return c;
    }

    @Before
    public void setUp() throws IOException {
        for (int i = 0; i < video.length; i++) video[i] = (byte) (i * 7);
        remoteCam = newCam("remote", 30 * 60_000L, 20 * 60_000L, 10 * 60_000L);
        selfCam = newCam("self", 15 * 60_000L, 5 * 60_000L);
        viewerServer = new HttpServer(0, selfCam, null, true, false);
        viewerServer.start();
        handler = makeHandler(true);
        viewerServer.setViewer(handler);
        remoteNewest = remoteCam.store.list().get(0).getName();
    }

    private ViewerHandler makeHandler(boolean cameraAvailable) {
        ViewerHandler.Config c = new ViewerHandler.Config();
        c.cams = ViewerCameras.parse("玄関=127.0.0.1:" + remoteCam.server.port() + "\nこのタブレット=self", viewerServer.port(), true).cams;
        assertEquals(2, c.cams.size());
        c.cameraAvailable = cameraAvailable;
        c.secret = new byte[32];
        c.cameraTzMinutes = 540;
        c.allowLoopbackCameras = true;
        return new ViewerHandler(selfCam, c, new ViewerHandler.Assets() {
            @Override public byte[] read(String n) throws IOException {
                File f = new File(STATIC, n);
                if (!f.isFile()) throw new IOException("missing " + n);
                return HttpServer.readAll(new java.io.FileInputStream(f));
            }
        });
    }

    @After
    public void tearDown() {
        handler.close();
        viewerServer.stop();
        for (Cam c : new Cam[] {remoteCam, selfCam}) {
            c.feeding = false;
            c.hub.close();
            c.server.stop();
        }
    }

    // ---- a tiny client ----

    private static final class Resp {
        int status;
        String head;
        byte[] body;

        String text() { return new String(body, UTF8); }
        JSONObject json() throws Exception { return new JSONObject(text()); }
        String header(String n) {
            for (String l : head.split("\r\n")) if (l.toLowerCase(Locale.US).startsWith(n.toLowerCase(Locale.US) + ":")) return l.substring(n.length() + 1).trim();
            return null;
        }
    }

    private Resp req(int port, String method, String path, String body, String... headers) throws IOException {
        Socket s = new Socket("127.0.0.1", port);
        try {
            s.setSoTimeout(10_000);
            boolean hostGiven = false;
            StringBuilder sb = new StringBuilder(method + " " + path + " HTTP/1.0\r\n");
            for (String h : headers) {
                sb.append(h).append("\r\n");
                if (h.toLowerCase(Locale.US).startsWith("host:")) hostGiven = true;
            }
            if (!hostGiven) sb.append("Host: 127.0.0.1:").append(port).append("\r\n");
            byte[] b = body == null ? null : body.getBytes(UTF8);
            if (b != null) sb.append("Content-Length: ").append(b.length).append("\r\n");
            sb.append("\r\n");
            OutputStream out = s.getOutputStream();
            out.write(sb.toString().getBytes(UTF8));
            if (b != null) out.write(b);
            out.flush();
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            InputStream in = s.getInputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) all.write(buf, 0, n);
            byte[] raw = all.toByteArray();
            int split = indexOf(raw, "\r\n\r\n".getBytes(UTF8));
            Resp r = new Resp();
            r.head = new String(raw, 0, split, UTF8);
            r.status = Integer.parseInt(r.head.split(" ")[1]);
            r.body = Arrays.copyOfRange(raw, split + 4, raw.length);
            return r;
        } finally {
            s.close();
        }
    }

    private Resp req(int port, String method, String path) throws IOException {
        return req(port, method, path, null);
    }

    private Resp get(String path, String... headers) throws IOException {
        return req(viewerServer.port(), "GET", path, null, headers);
    }

    private Resp post(String path, String json, String... extra) throws IOException {
        List<String> h = new ArrayList<>(Arrays.asList("X-Z4-Action: viewer", "Content-Type: application/json"));
        h.addAll(Arrays.asList(extra));
        return req(viewerServer.port(), "POST", path, json, h.toArray(new String[0]));
    }

    private static int indexOf(byte[] a, byte[] pat) {
        outer:
        for (int i = 0; i + pat.length <= a.length; i++) {
            for (int j = 0; j < pat.length; j++) if (a[i + j] != pat[j]) continue outer;
            return i;
        }
        throw new IllegalStateException("no header end");
    }

    private void refreshAll() {
        assertTrue(handler.refresh(camOf("c1"), true));
        assertTrue(handler.refresh(camOf("c2"), true));
    }

    private ViewerCameras.Cam camOf(String id) {
        ViewerCameras.Result r = ViewerCameras.parse("玄関=127.0.0.1:" + remoteCam.server.port() + "\nこのタブレット=self", viewerServer.port(), true);
        return ViewerCameras.find(r.cams, id);
    }

    // ---- screen files and basic safety ----

    @Test
    public void servesTheSharedScreenUnderViewer() throws Exception {
        Resp r = get("/viewer/");
        assertEquals(200, r.status);
        assertTrue(r.header("Content-Type").startsWith("text/html"));
        assertTrue(r.text().contains("Z4 ビューア"));
        assertTrue(r.text().contains("id=\"skipGaps\""));
        assertEquals("nosniff", r.header("X-Content-Type-Options"));
        assertTrue(r.header("Content-Security-Policy").contains("default-src 'self'"));
        assertTrue(get("/viewer/app.js").text().contains("const BASE"));
        assertTrue(get("/viewer/timeline.js").header("Content-Type").startsWith("application/javascript"));
        assertTrue(get("/viewer/style.css").header("Content-Type").startsWith("text/css"));
        assertEquals(404, get("/viewer/secret.txt").status);
        assertEquals(404, get("/viewer/../index.html").status);
        assertEquals(302, get("/viewer").status);
        assertEquals("/viewer/", get("/viewer").header("Location"));
        // the camera's own page is untouched
        assertEquals("<html>cam</html>", get("/").text());
    }

    @Test
    public void foreignHostHeaderIsRefused() throws Exception {
        assertEquals(400, get("/viewer/api/state", "Host: evil.example.com").status);
        assertEquals(400, get("/viewer/", "Host: evil.example.com:8080").status);
        assertEquals(200, get("/viewer/api/state", "Host: tablet:8080").status);
        assertEquals(200, get("/viewer/api/state", "Host: 192.168.1.20:8080").status);
    }

    @Test
    public void changesNeedTheHeaderAndTheSameOrigin() throws Exception {
        String body = "{\"on\":false}";
        assertEquals(403, req(viewerServer.port(), "POST", "/viewer/api/cam/c1/monitoring", body, "Content-Type: application/json").status);
        assertEquals(403, post("/viewer/api/cam/c1/monitoring", body, "Origin: http://evil.example").status);
        assertEquals(403, post("/viewer/api/bulk/delete", "{}", "Origin: null").status);
        assertTrue(remoteCam.monitoring);
        assertEquals(200, post("/viewer/api/cam/c1/monitoring", body, "Origin: http://127.0.0.1:" + viewerServer.port()).status);
        assertFalse(remoteCam.monitoring);
    }

    // ---- state and timeline ----

    @Test
    public void stateListsTheCamerasWithTheirStatusAfterARefresh() throws Exception {
        refreshAll();
        JSONObject st = get("/viewer/api/state").json();
        JSONArray cams = st.getJSONArray("cameras");
        assertEquals(2, cams.length());
        assertEquals("玄関", cams.getJSONObject(0).getString("name"));
        assertEquals("ok", cams.getJSONObject(0).getString("conn"));
        assertEquals(77, cams.getJSONObject(0).getJSONObject("status").getInt("battery"));
        assertEquals("android", st.getString("platform"));
        assertEquals("/", st.getString("settingsUrl"));
        assertFalse(st.getJSONObject("archive").getBoolean("supported"));
        assertEquals(5, st.getJSONObject("indexed").getInt("total"));
        assertEquals(3, cams.getJSONObject(0).getInt("recs"));
    }

    @Test
    public void aPageRequestWakesTheRefreshByItself() throws Exception {
        get("/viewer/api/state"); // nobody refreshed yet: the request starts it
        long end = System.currentTimeMillis() + 5000;
        String conn = "";
        while (System.currentTimeMillis() < end && !"ok".equals(conn)) {
            Thread.sleep(50);
            conn = get("/viewer/api/state").json().getJSONArray("cameras").getJSONObject(0).getString("conn");
        }
        assertEquals("ok", conn);
    }

    @Test
    public void timelineHasTheRecordingsOfAllCamerasAtTheirClockTimes() throws Exception {
        refreshAll();
        long now = System.currentTimeMillis();
        JSONObject tl = get("/viewer/api/timeline?from=" + (now - 3600_000) + "&to=" + (now + 60_000)).json();
        JSONArray c1 = tl.getJSONObject("cams").getJSONArray("c1");
        JSONArray c2 = tl.getJSONObject("cams").getJSONArray("c2");
        assertEquals(3, c1.length());
        assertEquals(2, c2.length());
        // 10 minutes ago, within the one second the file name cannot express
        assertEquals(now - 10 * 60_000L, c1.getJSONArray(2).getLong(0), 2000);
        assertEquals(remoteNewest, c1.getJSONArray(2).getString(3));
        assertEquals(5000, c1.getJSONArray(2).getLong(4));
        assertEquals(400, get("/viewer/api/timeline?from=5&to=5").status);
        assertEquals(400, get("/viewer/api/timeline?from=x&to=5").status);
        // only the asked cameras
        JSONObject one = get("/viewer/api/timeline?from=" + (now - 3600_000) + "&to=" + now + "&cams=c2").json();
        assertEquals(2, one.getJSONObject("cams").getJSONArray("c2").length());
        assertFalse(one.getJSONObject("cams").has("c1"));
    }

    // ---- relay: only the allowed things, Range included ----

    @Test
    public void recordingIsRelayedWithRange() throws Exception {
        String n = remoteNewest;
        Resp whole = get("/viewer/api/cam/c1/rec/" + n);
        assertEquals(200, whole.status);
        assertArrayEquals(video, whole.body);
        assertEquals("bytes", whole.header("Accept-Ranges"));
        Resp part = get("/viewer/api/cam/c1/rec/" + n, "Range: bytes=100-199");
        assertEquals(206, part.status);
        assertEquals("bytes 100-199/5000", part.header("Content-Range"));
        assertArrayEquals(Arrays.copyOfRange(video, 100, 200), part.body);
        Resp tail = get("/viewer/api/cam/c1/rec/" + n, "Range: bytes=-50");
        assertEquals(206, tail.status);
        assertArrayEquals(Arrays.copyOfRange(video, 4950, 5000), tail.body);
        assertEquals(416, get("/viewer/api/cam/c1/rec/" + n, "Range: bytes=99999-").status);
        assertEquals(404, get("/viewer/api/cam/c1/rec/20200101_000000.mp4").status);
    }

    @Test
    public void ownCameraIsServedDirectlyAlsoWithRange() throws Exception {
        String n = selfCam.store.list().get(0).getName();
        Resp part = get("/viewer/api/cam/c2/rec/" + n, "Range: bytes=10-19");
        assertEquals(206, part.status);
        assertArrayEquals(Arrays.copyOfRange(video, 10, 20), part.body);
        assertEquals(200, get("/viewer/api/cam/c2/thumb/" + n).status);
        assertEquals("image/jpeg", get("/viewer/api/cam/c2/thumb/" + n).header("Content-Type"));
    }

    @Test
    public void thumbnailIsRelayed() throws Exception {
        Resp t = get("/viewer/api/cam/c1/thumb/" + remoteNewest);
        assertEquals(200, t.status);
        assertEquals("image/jpeg", t.header("Content-Type"));
        assertEquals(6, t.body.length);
    }

    @Test
    public void nothingButTheAllowedFunctionsIsRelayed() throws Exception {
        for (String p : new String[] {
                "/viewer/api/cam/c1/api/settings", "/viewer/api/cam/c1/api/update", "/viewer/api/cam/c1/api/uptime",
                "/viewer/api/cam/c1/rec/..%2f..%2fapi%2fsettings", "/viewer/api/cam/c1/rec/20260101_000000.mp4.part",
                "/viewer/api/cam/c1/rec/", "/viewer/api/cam/c1/thumb/x", "/viewer/api/cam/c1/stream.mjpg",
                "/viewer/api/cam/c9/live", "/viewer/api/cam/c1", "/viewer/api/nothing", "/viewer/api/cam//rec/x"}) {
            assertEquals(p, 404, get(p).status);
        }
        assertEquals(0, remoteCam.pinChecks.get());
        assertEquals(404, post("/viewer/api/cam/c1/delete", "{}").status);
    }

    @Test
    public void downCameraAnswersBadGatewayNotAHang() throws Exception {
        remoteCam.server.stop();
        assertEquals(502, get("/viewer/api/cam/c1/rec/" + remoteNewest).status);
        assertFalse(handler.refresh(camOf("c1"), true));
        assertEquals("down", handler.index().conn("c1"));
    }

    @Test
    public void snapshotComesFromTheCamera() throws Exception {
        Resp s = get("/viewer/api/cam/c1/snapshot");
        assertEquals(200, s.status);
        assertEquals("image/jpeg", s.header("Content-Type"));
    }

    // ---- live: one upstream picture for everybody ----

    private static List<Integer> readFrames(Socket s, int want) throws IOException {
        InputStream in = s.getInputStream();
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int count = 0;
        long end = System.currentTimeMillis() + 8000;
        while (count < want && System.currentTimeMillis() < end) {
            int n = in.read(buf);
            if (n < 0) break;
            all.write(buf, 0, n);
            String t = new String(all.toByteArray(), "ISO-8859-1");
            count = t.split("--frame", -1).length - 1;
        }
        return Arrays.asList(count);
    }

    @Test
    public void liveIsOneConnectionToTheCameraWhateverTheNumberOfViewers() throws Exception {
        Socket a = new Socket("127.0.0.1", viewerServer.port());
        Socket b = new Socket("127.0.0.1", viewerServer.port());
        try {
            for (Socket s : new Socket[] {a, b}) {
                s.setSoTimeout(8000);
                s.getOutputStream().write(("GET /viewer/api/cam/c1/live HTTP/1.0\r\nHost: 127.0.0.1\r\n\r\n").getBytes(UTF8));
            }
            assertTrue(readFrames(a, 3).get(0) >= 3);
            assertTrue(readFrames(b, 3).get(0) >= 3);
            assertEquals(1, remoteCam.maxLiveClients); // the viewers share it: the camera makes JPEGs for one reader
        } finally {
            a.close();
            b.close();
        }
        // after the last viewer leaves, the camera is released (grace of a few seconds), so it stops making JPEGs
        long end = System.currentTimeMillis() + 9000;
        while (remoteCam.hub.clients() > 0 && System.currentTimeMillis() < end) Thread.sleep(100);
        assertEquals(0, remoteCam.hub.clients());
    }

    @Test
    public void ownLiveHoldsTheCamerasHubOnlyWhileWatched() throws Exception {
        assertEquals(0, selfCam.hub.clients());
        Socket a = new Socket("127.0.0.1", viewerServer.port());
        try {
            a.setSoTimeout(8000);
            a.getOutputStream().write(("GET /viewer/api/cam/c2/live HTTP/1.0\r\nHost: 127.0.0.1\r\n\r\n").getBytes(UTF8));
            assertTrue(readFrames(a, 2).get(0) >= 2);
            assertEquals(1, selfCam.hub.clients());
        } finally {
            a.close();
        }
        long end = System.currentTimeMillis() + 5000;
        while (selfCam.hub.clients() > 0 && System.currentTimeMillis() < end) Thread.sleep(50);
        assertEquals(0, selfCam.hub.clients());
    }

    @Test
    public void fourthLiveStreamOfOneCameraIsRefused() throws Exception {
        List<Socket> open = new ArrayList<>();
        try {
            for (int i = 0; i < 3; i++) {
                Socket s = new Socket("127.0.0.1", viewerServer.port());
                s.setSoTimeout(8000);
                s.getOutputStream().write(("GET /viewer/api/cam/c1/live HTTP/1.0\r\nHost: 127.0.0.1\r\n\r\n").getBytes(UTF8));
                open.add(s);
                assertTrue(readFrames(s, 1).get(0) >= 1);
            }
            assertEquals(503, get("/viewer/api/cam/c1/live").status);
        } finally {
            for (Socket s : open) s.close();
        }
    }

    @Test
    public void liveStopsWhenTheTabletIsHot() throws Exception {
        handler.setThermal(ThermalPolicy.Level.HOT);
        assertEquals(503, get("/viewer/api/cam/c1/live").status);
        assertEquals(503, get("/viewer/api/cam/c2/live").status);
        assertTrue(get("/viewer/api/state").json().getString("notice").contains("高温"));
        assertEquals(200, get("/viewer/api/cam/c1/rec/" + remoteNewest).status); // playing a file stays possible
        handler.setThermal(ThermalPolicy.Level.NORMAL);
        assertFalse(get("/viewer/api/state").json().has("notice"));
    }

    // ---- monitoring switch with the camera's kiosk PIN ----

    @Test
    public void monitoringIsRelayedWithoutPinWhenTheKioskIsOff() throws Exception {
        assertEquals(200, post("/viewer/api/cam/c1/monitoring", "{\"on\":false}").status);
        assertFalse(remoteCam.monitoring);
        assertEquals(200, post("/viewer/api/cam/c2/monitoring", "{\"on\":false}").status);
        assertFalse(selfCam.monitoring);
    }

    @Test
    public void otherCamerasPinAnswersArePassedOnAsTheyAre() throws Exception {
        remoteCam.pin = "2468";
        Resp none = post("/viewer/api/cam/c1/monitoring", "{\"on\":false}");
        assertEquals(401, none.status);
        assertEquals("pin_required", none.json().getString("error"));
        Resp wrong = post("/viewer/api/cam/c1/monitoring", "{\"on\":false,\"pin\":\"1111\"}");
        assertEquals(401, wrong.status);
        assertEquals("pin_wrong", wrong.json().getString("error"));
        assertTrue(remoteCam.monitoring);
        assertEquals(200, post("/viewer/api/cam/c1/monitoring", "{\"on\":false,\"pin\":\"2468\"}").status);
        assertFalse(remoteCam.monitoring);
        remoteCam.gateOverride = 3;
        Resp locked = post("/viewer/api/cam/c1/monitoring", "{\"on\":true,\"pin\":\"2468\"}");
        assertEquals(429, locked.status);
        assertEquals("pin_locked", locked.json().getString("error"));
    }

    @Test
    public void ownCameraUsesTheKiosksPinCheckInternally() throws Exception {
        selfCam.pin = "9999";
        int before = selfCam.pinChecks.get();
        Resp none = post("/viewer/api/cam/c2/monitoring", "{\"on\":false}");
        assertEquals(401, none.status);
        assertEquals("pin_required", none.json().getString("error"));
        assertEquals("pin_wrong", post("/viewer/api/cam/c2/monitoring", "{\"on\":false,\"pin\":\"0\"}").json().getString("error"));
        assertTrue(selfCam.monitoring);
        assertEquals(200, post("/viewer/api/cam/c2/monitoring", "{\"on\":false,\"pin\":\"9999\"}").status);
        assertFalse(selfCam.monitoring);
        assertEquals(3, selfCam.pinChecks.get() - before);
        selfCam.gateOverride = 3;
        assertEquals(429, post("/viewer/api/cam/c2/monitoring", "{\"on\":true,\"pin\":\"9999\"}").status);
    }

    @Test
    public void thePinIsNotKeptAnywhere() throws Exception {
        remoteCam.pin = "31415";
        post("/viewer/api/cam/c1/monitoring", "{\"on\":false,\"pin\":\"31415\"}");
        refreshAll();
        assertFalse(get("/viewer/api/state").text().contains("31415"));
        assertFalse(get("/viewer/api/timeline?from=0&to=" + System.currentTimeMillis()).text().contains("31415"));
    }

    // ---- bulk delete ----

    private JSONObject previewAll(long from, long to) throws Exception {
        Resp r = post("/viewer/api/bulk/preview", "{\"from\":" + from + ",\"to\":" + to + ",\"cams\":[\"c1\",\"c2\"],\"scope\":\"camera\"}");
        assertEquals(r.text(), 200, r.status);
        return r.json();
    }

    private Resp deleteAll(long from, long to, String token) throws Exception {
        return post("/viewer/api/bulk/delete", "{\"from\":" + from + ",\"to\":" + to + ",\"cams\":[\"c1\",\"c2\"],\"scope\":\"camera\",\"token\":\"" + token + "\"}");
    }

    @Test
    public void bulkDeletePreviewsThenDeletesOnBothCameras() throws Exception {
        long now = System.currentTimeMillis();
        JSONObject p = previewAll(now - 3600_000, now + 60_000);
        assertEquals(5, p.getInt("count"));
        assertEquals(5 * 5000, p.getLong("camBytes"));
        assertEquals(0, p.getInt("protected"));
        Resp d = deleteAll(now - 3600_000, now + 60_000, p.getString("token"));
        assertEquals(d.text(), 200, d.status);
        assertEquals(5, d.json().getInt("deletedCamera"));
        assertEquals(0, d.json().getInt("failedCamera"));
        assertEquals(0, remoteCam.store.list().size());
        assertEquals(0, selfCam.store.list().size());
        assertEquals(0, handler.index().recs("c1").size());
    }

    @Test
    public void bulkDeleteRespectsTheRange() throws Exception {
        long now = System.currentTimeMillis();
        // only what started 25..8 minutes ago: remote 20 and 10 min, self 15 min
        JSONObject p = previewAll(now - 25 * 60_000L, now - 8 * 60_000L);
        assertEquals(3, p.getInt("count"));
        assertEquals(200, deleteAll(now - 25 * 60_000L, now - 8 * 60_000L, p.getString("token")).status);
        assertEquals(1, remoteCam.store.list().size()); // the 30-minute-old one stays
        assertEquals(1, selfCam.store.list().size());   // the 5-minute-old one stays
    }

    @Test
    public void recordingInProgressIsNeverDeleted() throws Exception {
        remoteCam.state = "recording";
        long now = System.currentTimeMillis();
        JSONObject p = previewAll(now - 3600_000, now + 60_000);
        assertEquals(4, p.getInt("count"));
        assertEquals(1, p.getInt("protected"));
        assertEquals(200, deleteAll(now - 3600_000, now + 60_000, p.getString("token")).status);
        assertEquals(1, remoteCam.store.list().size());
        assertEquals(remoteNewest, remoteCam.store.list().get(0).getName());
        assertEquals(0, selfCam.store.list().size());
    }

    @Test
    public void changedStateBetweenPreviewAndDeleteRefusesEverything() throws Exception {
        long now = System.currentTimeMillis();
        JSONObject p = previewAll(now - 3600_000, now + 60_000);
        // the storage rotation of the camera removes its oldest recording meanwhile
        File oldest = remoteCam.store.list().get(2);
        assertTrue(remoteCam.store.deleteRecording(oldest));
        Resp d = deleteAll(now - 3600_000, now + 60_000, p.getString("token"));
        assertEquals(409, d.status);
        assertEquals(2, remoteCam.store.list().size()); // nothing else was touched
        assertEquals(2, selfCam.store.list().size());
        // a fresh preview works again
        JSONObject p2 = previewAll(now - 3600_000, now + 60_000);
        assertEquals(4, p2.getInt("count"));
        // the camera starts recording meanwhile: its newest file drops out, so the old token no longer fits
        remoteCam.state = "recording";
        assertEquals(409, deleteAll(now - 3600_000, now + 60_000, p2.getString("token")).status);
        assertEquals(4, remoteCam.store.list().size() + selfCam.store.list().size());
    }

    @Test
    public void bulkDeleteNeedsAValidTokenForExactlyThisRequest() throws Exception {
        long now = System.currentTimeMillis();
        JSONObject p = previewAll(now - 3600_000, now + 60_000);
        assertEquals(409, deleteAll(now - 3600_000, now + 60_000, "").status);
        assertEquals(409, deleteAll(now - 3600_000, now + 60_000, "123.abc").status);
        assertEquals(409, deleteAll(now - 1800_000, now + 60_000, p.getString("token")).status); // another range
        assertEquals(5, remoteCam.store.list().size() + selfCam.store.list().size());
        Resp other = post("/viewer/api/bulk/delete", "{\"from\":" + (now - 3600_000) + ",\"to\":" + (now + 60_000)
                + ",\"cams\":[\"c1\"],\"scope\":\"camera\",\"token\":\"" + p.getString("token") + "\"}"); // another camera set
        assertEquals(409, other.status);
        assertEquals(400, post("/viewer/api/bulk/preview", "{\"from\":5,\"to\":4,\"cams\":[\"c1\"],\"scope\":\"camera\"}").status);
        assertEquals(400, post("/viewer/api/bulk/preview", "{\"from\":1,\"to\":4,\"cams\":[\"c1\"],\"scope\":\"pc\"}").status);
        assertEquals(400, post("/viewer/api/bulk/preview", "not json").status);
    }

    @Test
    public void bulkDeleteRefusesWhileACameraDoesNotAnswer() throws Exception {
        long now = System.currentTimeMillis();
        JSONObject p = previewAll(now - 3600_000, now + 60_000);
        remoteCam.server.stop();
        Resp d = deleteAll(now - 3600_000, now + 60_000, p.getString("token"));
        assertEquals(409, d.status);
        assertEquals(2, selfCam.store.list().size()); // the other camera's recordings stay too
    }

    // ---- viewer-only mode: no camera on this tablet ----

    @Test
    public void ownCameraIsNotAvailableInViewerOnlyMode() throws Exception {
        handler.close();
        handler = makeHandler(false);
        viewerServer.setViewer(handler);
        assertFalse(handler.refresh(camOf("c2"), true));
        assertEquals(502, get("/viewer/api/cam/c2/rec/" + selfCam.store.list().get(0).getName()).status);
        assertEquals(502, post("/viewer/api/cam/c2/monitoring", "{\"on\":false}").status);
        assertTrue(get("/viewer/api/state").json().getJSONArray("cameras").getJSONObject(1).getString("error").contains("ビューア専用"));
        assertTrue(handler.refresh(camOf("c1"), true)); // the other camera still works
    }

    // ---- never leaves the home network ----

    @Test
    public void aCameraOnAPublicAddressIsNeverContacted() throws Exception {
        java.util.Timer t = new java.util.Timer(true);
        try {
            for (String host : new String[] {"8.8.8.8", "203.0.113.9", "100.64.1.1"}) {
                try {
                    new RemoteLink(host, 8080, t, false).statusJson();
                    org.junit.Assert.fail("connected to " + host);
                } catch (IOException e) {
                    assertTrue(e.getMessage(), e.getMessage().contains("家の中"));
                }
            }
            try {
                new RemoteLink("127.0.0.1", remoteCam.server.port(), t, false).statusJson(); // loopback is not a camera either
                org.junit.Assert.fail("connected to loopback");
            } catch (IOException e) {
                assertTrue(e.getMessage().contains("家の中"));
            }
        } finally {
            t.cancel();
        }
    }

    // ---- the Internet-facing port: password, hash, block ----

    @Test
    public void outsideServerNeedsThePasswordForTheViewerToo() throws Exception {
        String stored = PasswordHash.hash("long-enough-1");
        selfCam.password = stored;
        HttpServer remote = new HttpServer(0, selfCam, null, false, true);
        remote.setViewer(handler);
        remote.start();
        try {
            int p = remote.port();
            assertEquals(401, req(p, "GET", "/viewer/").status);
            assertEquals(401, req(p, "GET", "/viewer/api/state").status);
            String ok = "Authorization: Basic " + java.util.Base64.getEncoder().encodeToString("u:long-enough-1".getBytes(UTF8));
            Resp r = req(p, "GET", "/viewer/", null, ok);
            assertEquals(200, r.status);
            assertTrue(r.text().contains("Z4 ビューア"));
            assertEquals(206, req(p, "GET", "/viewer/api/cam/c1/rec/" + remoteNewest, null, ok, "Range: bytes=0-9").status);
            // five wrong passwords block the address for 15 minutes, even for the right one
            String bad = "Authorization: Basic " + java.util.Base64.getEncoder().encodeToString("u:wrong-password".getBytes(UTF8));
            for (int i = 0; i < 5; i++) assertEquals(401, req(p, "GET", "/viewer/", null, bad).status);
            assertEquals(429, req(p, "GET", "/viewer/", null, ok).status);
            assertEquals(429, req(p, "GET", "/viewer/api/state", null, ok).status);
        } finally {
            remote.stop();
        }
    }

    @Test
    public void outsideServerWithoutPasswordServesNothing() throws Exception {
        selfCam.password = "";
        HttpServer remote = new HttpServer(0, selfCam, null, false, true);
        remote.setViewer(handler);
        remote.start();
        try {
            assertEquals(403, req(remote.port(), "GET", "/viewer/").status);
        } finally {
            remote.stop();
        }
    }

    @Test
    public void viewerIsNotServedWhenTheModeHasNone() throws Exception {
        viewerServer.setViewer(null);
        assertEquals(404, get("/viewer/").status);
        assertEquals(404, get("/viewer/api/state").status);
        assertEquals(404, post("/viewer/api/bulk/delete", "{}").status);
        assertEquals(200, get("/api/status").status);
    }

    @Test
    public void theCameraApiOfTheSameServerIsUnchanged() throws Exception {
        assertEquals(2, new JSONArray(get("/api/recordings").text()).length());
        assertEquals(200, get("/api/status").status);
    }
}
