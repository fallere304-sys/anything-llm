package com.z4motioncam;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class HttpServerTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private File dir;
    /** Configured like the app's LAN server: home network only, never asks for a password. */
    private HttpServer server;
    /** Configured like the Internet-facing server (without TLS here): password required. */
    private HttpServer remote;
    private int target;
    private FrameHub hub;
    private String password = "";
    private java.util.Map<String, String> lastChanges;
    private volatile boolean monitoringOn = true;
    /** The fake kiosk PIN: null = kiosk off (no gate), otherwise the PIN that must be sent. */
    private byte[] video;
    private volatile String lastUpdateAction;
    private final java.util.concurrent.atomic.AtomicInteger thumbMade = new java.util.concurrent.atomic.AtomicInteger();

    @Before
    public void setUp() throws IOException {
        dir = tmp.newFolder("rec");
        video = new byte[1000];
        for (int i = 0; i < video.length; i++) video[i] = (byte) i;
        FileOutputStream out = new FileOutputStream(new File(dir, "20260101_120000.mp4"));
        out.write(video);
        out.close();
        final RecordingStore store = new RecordingStore(dir, 0);
        store.setThumbMaker(new RecordingStore.ThumbMaker() {
            @Override public boolean make(File v, File out) {
                thumbMade.incrementAndGet();
                try {
                    FileOutputStream o = new FileOutputStream(out);
                    o.write(new byte[] {(byte) 0xFF, (byte) 0xD8, 7, 7, 7, (byte) 0xFF, (byte) 0xD9});
                    o.close();
                    return true;
                } catch (IOException e) {
                    return false;
                }
            }
        });
        hub = new FrameHub();
        HttpServer.Backend backend = new HttpServer.Backend() {
            @Override public byte[] indexHtml() { return "<html>hi</html>".getBytes(StandardCharsets.UTF_8); }
            @Override public String statusJson() { return "{\"state\":\"watching\"}"; }
            @Override public RecordingStore store() { return store; }
            @Override public FrameHub frames() { return hub; }
            @Override public String password() { return password; }
            @Override public String uptimeJson() { return "{\"current\":{}}"; }
            @Override public boolean monitoring() { return monitoringOn; }
            @Override public void setMonitoring(boolean on) { monitoringOn = on; }
            @Override public String settingsJson() { return "{\"groups\":[]}"; }
            @Override public String updateJson() { return "{\"phase\":\"idle\"}"; }
            @Override public UpdatePush.Result acceptUpdate(String code, InputStream body, long length) { return UpdatePush.Result.fail(403, "no"); }
            @Override public String updateAction(String action) { lastUpdateAction = action; return action.equals("install") ? "導入できません" : null; }
            @Override public String updateSettings(java.util.Map<String, String> changes) {
                lastChanges = changes;
                return changes.containsKey("fps") && changes.get("fps").equals("99") ? "選択できない値です: fps" : null;
            }
        };
        server = new HttpServer(0, backend, null, true, false);
        server.start();
        remote = new HttpServer(0, backend, null, false, true);
        remote.start();
        target = server.port();
    }

    private void useRemote() {
        target = remote.port();
    }

    @After
    public void tearDown() {
        hub.close();
        server.stop();
        remote.stop();
    }

    private static final class Resp {
        String head;
        byte[] body;
    }

    private Resp get(String path, String... headers) throws IOException {
        return request("GET", path, null, headers);
    }

    private Resp post(String path, String body, String... headers) throws IOException {
        return request("POST", path, body, headers);
    }

    private Resp request(String method, String path, String body, String... headers) throws IOException {
        Socket s = new Socket("127.0.0.1", target);
        s.setSoTimeout(5000);
        byte[] bodyBytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        StringBuilder req = new StringBuilder(method + " " + path + " HTTP/1.1\r\nHost: x\r\n");
        for (String h : headers) req.append(h).append("\r\n");
        if (body != null) req.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
        req.append("\r\n");
        OutputStream o = s.getOutputStream();
        o.write(req.toString().getBytes(StandardCharsets.UTF_8));
        o.write(bodyBytes);
        o.flush();
        InputStream in = s.getInputStream();
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) all.write(buf, 0, n);
        s.close();
        byte[] raw = all.toByteArray();
        String text = new String(raw, StandardCharsets.ISO_8859_1);
        int split = text.indexOf("\r\n\r\n");
        Resp r = new Resp();
        r.head = text.substring(0, split);
        r.body = java.util.Arrays.copyOfRange(raw, split + 4, raw.length);
        return r;
    }

    @Test
    public void servesPageStatusAndList() throws IOException {
        assertTrue(get("/").head.startsWith("HTTP/1.0 200"));
        assertEquals("{\"state\":\"watching\"}", new String(get("/api/status").body, StandardCharsets.UTF_8));
        String list = new String(get("/api/recordings").body, StandardCharsets.UTF_8);
        assertTrue(list, list.startsWith("[{\"name\":\"20260101_120000.mp4\",\"size\":1000"));
        assertTrue(get("/nope").head.startsWith("HTTP/1.0 404"));
        assertTrue(get("/rec/..%2F..%2Fetc%2Fpasswd").head.startsWith("HTTP/1.0 404"));
    }

    @Test
    public void servesVideoWithRanges() throws IOException {
        Resp full = get("/rec/20260101_120000.mp4");
        assertTrue(full.head.startsWith("HTTP/1.0 200"));
        assertTrue(full.head.contains("Accept-Ranges: bytes"));
        assertArrayEquals(video, full.body);

        Resp part = get("/rec/20260101_120000.mp4", "Range: bytes=100-199");
        assertTrue(part.head, part.head.startsWith("HTTP/1.0 206"));
        assertTrue(part.head.contains("Content-Range: bytes 100-199/1000"));
        assertArrayEquals(java.util.Arrays.copyOfRange(video, 100, 200), part.body);

        Resp tail = get("/rec/20260101_120000.mp4", "Range: bytes=-10");
        assertTrue(tail.head.contains("Content-Range: bytes 990-999/1000"));
        assertEquals(10, tail.body.length);

        assertTrue(get("/rec/20260101_120000.mp4", "Range: bytes=5000-").head.startsWith("HTTP/1.0 416"));
    }

    @Test
    public void rangeParsing() {
        assertArrayEquals(new long[] {0, 999, 0}, HttpServer.parseRange(null, 1000));
        assertArrayEquals(new long[] {0, 999, 1}, HttpServer.parseRange("bytes=0-", 1000));
        assertArrayEquals(new long[] {500, 999, 1}, HttpServer.parseRange("bytes=500-5000", 1000));
        assertArrayEquals(new long[] {0, 999, 1}, HttpServer.parseRange("bytes=-5000", 1000));
        assertNull(HttpServer.parseRange("bytes=1000-", 1000));
        assertNull(HttpServer.parseRange("bytes=10-5", 1000));
        assertArrayEquals(new long[] {0, 999, 0}, HttpServer.parseRange("bytes=x-y", 1000));
    }

    @Test
    public void lanServerNeverAsksForPassword() throws IOException {
        password = "secret"; // set for remote viewing
        assertTrue(get("/api/status").head.startsWith("HTTP/1.0 200"));
        assertTrue(get("/").head.startsWith("HTTP/1.0 200"));
        Resp r = post("/api/delete", "20260101_120000.mp4", "X-MotionCam-Action: delete");
        assertTrue(r.head, r.head.startsWith("HTTP/1.0 200"));
        assertFalse(new File(dir, "20260101_120000.mp4").exists());
    }

    @Test
    public void remoteServerRefusesEverythingWithoutPassword() throws IOException {
        useRemote();
        assertTrue(get("/api/status").head.startsWith("HTTP/1.0 403"));
    }

    @Test
    public void passwordProtection() throws IOException {
        useRemote();
        password = "secret";
        Resp denied = get("/api/status");
        assertTrue(denied.head.startsWith("HTTP/1.0 401"));
        assertTrue(denied.head.contains("WWW-Authenticate: Basic"));
        // "papa:secret"
        assertTrue(get("/api/status", "Authorization: Basic cGFwYTpzZWNyZXQ=").head.startsWith("HTTP/1.0 200"));
        // "papa:wrong"
        assertTrue(get("/api/status", "Authorization: Basic cGFwYTp3cm9uZw==").head.startsWith("HTTP/1.0 401"));
        assertFalse(HttpServer.checkBasicAuth("Basic !!!", "secret"));
        assertFalse(HttpServer.checkBasicAuth("Basic OnNlY3JldHg=", "secret")); // ":secretx"
        assertTrue(HttpServer.checkBasicAuth("basic OnNlY3JldA==", "secret")); // ":secret"
    }

    @Test
    public void mjpegStreamsFramesOnlyWhileWatched() throws Exception {
        assertFalse(hub.isWanted(System.currentTimeMillis()));
        final Socket s = new Socket("127.0.0.1", server.port());
        s.setSoTimeout(5000);
        s.getOutputStream().write("GET /stream.mjpg HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        InputStream in = s.getInputStream();
        // Wait until the server registered the viewer.
        for (int i = 0; i < 100 && hub.clients() == 0; i++) Thread.sleep(20);
        assertTrue(hub.isWanted(System.currentTimeMillis()));
        hub.publish(new byte[] {(byte) 0xFF, (byte) 0xD8, 1, 2, 3});
        ByteArrayOutputStream got = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        while (!new String(got.toByteArray(), StandardCharsets.ISO_8859_1).contains("Content-Length: 5\r\n\r\n")) {
            int n = in.read(buf);
            if (n < 0) break;
            got.write(buf, 0, n);
        }
        String text = new String(got.toByteArray(), StandardCharsets.ISO_8859_1);
        assertTrue(text, text.contains("multipart/x-mixed-replace; boundary=frame"));
        assertTrue(text.contains("--frame\r\nContent-Type: image/jpeg"));
        s.close();
        // Viewer gone -> the next write fails and the client slot is released.
        for (int i = 0; i < 100 && hub.clients() > 0; i++) {
            hub.publish(new byte[] {1});
            Thread.sleep(20);
        }
        assertEquals(0, hub.clients());
    }

    @Test
    public void snapshotRequestsAFrame() throws Exception {
        Thread producer = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    for (int i = 0; i < 100 && !hub.isWanted(System.currentTimeMillis()); i++) Thread.sleep(20);
                    hub.publish(new byte[] {9, 9});
                } catch (InterruptedException ignored) {
                    // test ends
                }
            }
        });
        producer.start();
        Resp r = get("/snapshot.jpg");
        producer.join();
        assertTrue(r.head.startsWith("HTTP/1.0 200"));
        assertArrayEquals(new byte[] {9, 9}, r.body);
    }

    @Test
    public void servesThumbnailMadeOnceAndCached() throws IOException {
        Resp r = get("/thumb/20260101_120000.mp4");
        assertTrue(r.head, r.head.startsWith("HTTP/1.0 200"));
        assertTrue(r.head, r.head.contains("Content-Type: image/jpeg"));
        assertTrue(r.head, r.head.contains("Cache-Control: max-age=86400"));
        assertArrayEquals(new byte[] {(byte) 0xFF, (byte) 0xD8, 7, 7, 7, (byte) 0xFF, (byte) 0xD9}, r.body);
        get("/thumb/20260101_120000.mp4");
        assertEquals("made only once", 1, thumbMade.get());
        assertTrue(new File(dir, ".thumbs/20260101_120000.mp4.jpg").isFile());
        // The thumbnail folder never shows up in the list of recordings.
        String list = new String(get("/api/recordings").body, StandardCharsets.UTF_8);
        assertTrue(list, list.startsWith("[{\"name\":\"20260101_120000.mp4\"") && list.indexOf("name", 20) < 0);
    }

    @Test
    public void thumbnailForUnknownOrUnsafeNamesIs404() throws IOException {
        assertTrue(get("/thumb/20990101_000000.mp4").head.startsWith("HTTP/1.0 404"));
        assertTrue(get("/thumb/..%2F..%2Fetc%2Fpasswd").head.startsWith("HTTP/1.0 404"));
        assertTrue(get("/thumb/../rec/20260101_120000.mp4").head.startsWith("HTTP/1.0 404"));
        assertTrue(get("/thumb/").head.startsWith("HTTP/1.0 404"));
        assertEquals(0, thumbMade.get());
    }

    @Test
    public void deletingARecordingRemovesItsThumbnail() throws IOException {
        get("/thumb/20260101_120000.mp4");
        File t = new File(dir, ".thumbs/20260101_120000.mp4.jpg");
        assertTrue(t.isFile());
        Resp r = post("/api/delete", "20260101_120000.mp4", "X-Z4-Action: delete");
        assertTrue(new String(r.body, StandardCharsets.UTF_8), new String(r.body, StandardCharsets.UTF_8).contains("\"deleted\":[\"20260101_120000.mp4\"]"));
        assertFalse(t.exists());
    }

    @Test
    public void thumbnailNeedsThePasswordOnTheOutsideServer() throws IOException {
        password = "secret-pass1";
        useRemote();
        assertTrue(get("/thumb/20260101_120000.mp4").head.startsWith("HTTP/1.0 401"));
        String basic = "Authorization: Basic " + java.util.Base64.getEncoder().encodeToString("z4:secret-pass1".getBytes(StandardCharsets.UTF_8));
        assertTrue(get("/thumb/20260101_120000.mp4", basic).head.startsWith("HTTP/1.0 200"));
    }

    private void addRecording(String name, int size) throws IOException {
        FileOutputStream out = new FileOutputStream(new File(dir, name));
        out.write(new byte[size]);
        out.close();
    }

    @Test
    public void deletesSelectedRecordings() throws IOException {
        addRecording("20260102_120000.mp4", 10);
        addRecording("20260103_120000.mp4", 10);
        addRecording("20260104_120000.mp4.part", 10);
        Resp r = post("/api/delete", "20260101_120000.mp4\n20260102_120000.mp4\n../x.mp4\n20260104_120000.mp4.part",
                "X-MotionCam-Action: delete");
        assertTrue(r.head, r.head.startsWith("HTTP/1.0 200"));
        assertEquals("{\"deleted\":[\"20260101_120000.mp4\",\"20260102_120000.mp4\"],"
                + "\"failed\":[\"../x.mp4\",\"20260104_120000.mp4.part\"]}",
                new String(r.body, StandardCharsets.UTF_8));
        assertFalse(new File(dir, "20260101_120000.mp4").exists());
        assertTrue(new File(dir, "20260103_120000.mp4").exists());
        assertTrue("recording in progress is never deleted", new File(dir, "20260104_120000.mp4.part").exists());
    }

    @Test
    public void deleteRequiresCustomHeader() throws IOException {
        // A cross-site form post cannot set this header, so it cannot delete anything.
        Resp r = post("/api/delete", "20260101_120000.mp4");
        assertTrue(r.head.startsWith("HTTP/1.0 403"));
        // Android WebView-based browsers overwrite X-Requested-With with the app's package name;
        // deletion must not depend on that header.
        r = post("/api/delete", "20260101_120000.mp4", "X-Requested-With: jp.naver.line.android");
        assertTrue(r.head.startsWith("HTTP/1.0 403"));
        assertTrue(new File(dir, "20260101_120000.mp4").exists());
        r = post("/api/delete", "20260101_120000.mp4",
                "X-Requested-With: jp.naver.line.android", "X-MotionCam-Action: delete");
        assertTrue(r.head.startsWith("HTTP/1.0 200"));
        assertFalse(new File(dir, "20260101_120000.mp4").exists());
    }

    @Test
    public void remoteDeleteRequiresPassword() throws IOException {
        useRemote();
        password = "secret";
        Resp r = post("/api/delete", "20260101_120000.mp4", "X-MotionCam-Action: delete");
        assertTrue(r.head.startsWith("HTTP/1.0 401"));
        assertTrue(new File(dir, "20260101_120000.mp4").exists());
    }

    @Test
    public void zipsSelectedRecordings() throws IOException {
        addRecording("20260102_120000.mp4", 300);
        addRecording("20260103_120000.mp4", 5);
        // Browser form encoding: newlines become %0D%0A.
        Resp r = post("/api/zip", "names=20260101_120000.mp4%0D%0A20260102_120000.mp4%0D%0Anope.mp4",
                "Content-Type: application/x-www-form-urlencoded");
        assertTrue(r.head, r.head.startsWith("HTTP/1.0 200"));
        assertTrue(r.head.contains("Content-Type: application/zip"));
        assertTrue(r.head.contains("Content-Disposition: attachment; filename=\"z4motioncam_"));
        java.util.zip.ZipInputStream zin = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(r.body));
        java.util.zip.ZipEntry e1 = zin.getNextEntry();
        assertEquals("20260101_120000.mp4", e1.getName());
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        byte[] buf = new byte[512];
        int n;
        while ((n = zin.read(buf)) > 0) content.write(buf, 0, n);
        assertArrayEquals(video, content.toByteArray());
        assertEquals("20260102_120000.mp4", zin.getNextEntry().getName());
        assertNull(zin.getNextEntry());
    }

    @Test
    public void zipWithoutValidNamesIsRejected() throws IOException {
        assertTrue(post("/api/zip", "names=..%2Fsecret").head.startsWith("HTTP/1.0 400"));
    }

    @Test
    public void oversizedBodyIsNotRead() throws IOException {
        // The server answers 413 and closes without reading a body over the 256 KB limit.
        String head = "POST /api/delete HTTP/1.1\r\nContent-Length: 300000\r\n\r\n";
        HttpServer.Request big = HttpServer.Request.read(
                new java.io.ByteArrayInputStream(head.getBytes(StandardCharsets.UTF_8)));
        assertNull(big.body);
        HttpServer.Request small = HttpServer.Request.read(new java.io.ByteArrayInputStream(
                "POST /x HTTP/1.1\r\nContent-Length: 3\r\n\r\nabc".getBytes(StandardCharsets.UTF_8)));
        assertEquals("abc", new String(small.body, StandardCharsets.UTF_8));
    }

    @Test
    public void formAndNameParsing() {
        assertEquals("a b\nc", HttpServer.parseForm("names=a+b&names=c&x").get("names"));
        assertEquals("", HttpServer.parseForm("names=a+b&names=c&x").get("x"));
        assertEquals(java.util.Arrays.asList("a", "b", "c"), HttpServer.splitNames(" a\r\nb,,c\n"));
    }

    @Test
    public void locksOutAfterRepeatedWrongPasswords() throws IOException {
        useRemote();
        password = "secret";
        String wrong = "Authorization: Basic cGFwYTp3cm9uZw=="; // papa:wrong
        for (int i = 0; i < 5; i++) assertTrue(get("/api/status", wrong).head.startsWith("HTTP/1.0 401"));
        // Even the right password is refused while blocked.
        assertTrue(get("/api/status", "Authorization: Basic cGFwYTpzZWNyZXQ=").head.startsWith("HTTP/1.0 429"));
    }

    @Test
    public void missingCredentialsDoNotCountAsFailures() throws IOException {
        useRemote();
        password = "secret";
        for (int i = 0; i < 8; i++) assertTrue(get("/api/status").head.startsWith("HTTP/1.0 401"));
        assertTrue(get("/api/status", "Authorization: Basic cGFwYTpzZWNyZXQ=").head.startsWith("HTTP/1.0 200"));
    }

    @Test
    public void settingsCanBeReadAndChanged() throws IOException {
        assertEquals("{\"groups\":[]}", new String(get("/api/settings").body, StandardCharsets.UTF_8));
        Resp ok = post("/api/settings", "fps=5&post_record_sec=180&password=long%20pass%21",
                "X-MotionCam-Action: settings", "Content-Type: application/x-www-form-urlencoded");
        assertTrue(ok.head, ok.head.startsWith("HTTP/1.0 200"));
        assertEquals("{\"ok\":true}", new String(ok.body, StandardCharsets.UTF_8));
        assertEquals("5", lastChanges.get("fps"));
        assertEquals("180", lastChanges.get("post_record_sec"));
        assertEquals("long pass!", lastChanges.get("password"));
        Resp bad = post("/api/settings", "fps=99", "X-MotionCam-Action: settings");
        assertTrue(bad.head.startsWith("HTTP/1.0 400"));
        assertTrue(new String(bad.body, StandardCharsets.UTF_8).contains("\"ok\":false"));
    }

    @Test
    public void settingsChangeNeedsCustomHeader() throws IOException {
        lastChanges = null;
        assertTrue(post("/api/settings", "fps=5").head.startsWith("HTTP/1.0 403"));
        assertTrue(lastChanges == null);
    }

    @Test
    public void recordingListHasDuration() throws IOException {
        String list = new String(get("/api/recordings").body, StandardCharsets.UTF_8);
        // The fixture is not a real MP4, so the duration is unknown (-1).
        assertTrue(list, list.contains("\"duration\":-1"));
    }

    @Test
    public void updateStateIsReadable() throws IOException {
        Resp r = get("/api/update");
        assertTrue(r.head.contains("200"));
        assertEquals("{\"phase\":\"idle\"}", new String(r.body, StandardCharsets.UTF_8));
    }

    @Test
    public void updateActionsNeedTheHeaderAndAKnownAction() throws IOException {
        assertTrue(post("/api/update", "action=check").head.contains("403"));
        assertNull(lastUpdateAction);
        assertTrue(post("/api/update", "action=format", "X-Z4-Action: update").head.contains("400"));
        assertNull(lastUpdateAction);
        Resp ok = post("/api/update", "action=check", "X-Z4-Action: update");
        assertEquals("{\"ok\":true,\"message\":null}", new String(ok.body, StandardCharsets.UTF_8));
        assertEquals("check", lastUpdateAction);
    }

    @Test
    public void updateFailureMessageIsPassedOn() throws IOException {
        Resp r = post("/api/update", "action=install", "X-Z4-Action: update");
        assertTrue(new String(r.body, StandardCharsets.UTF_8).startsWith("{\"ok\":false,\"message\":\"導入できません\""));
    }

    @Test
    public void updateIsPasswordProtectedOnTheInternetPort() throws IOException {
        useRemote();
        password = "longenough";
        assertTrue(get("/api/update").head.contains("401"));
        assertTrue(post("/api/update", "action=check", "X-Z4-Action: update").head.contains("401"));
        assertNull(lastUpdateAction);
    }

    @Test
    public void monitoringCanBeSwitchedOffAndOn() throws IOException {
        Resp off = post("/api/monitoring", "on=false", "X-MotionCam-Action: monitoring");
        assertTrue(off.head, off.head.startsWith("HTTP/1.0 200"));
        assertEquals("{\"ok\":true,\"monitoring\":false}", new String(off.body, StandardCharsets.UTF_8));
        assertFalse(monitoringOn);
        // The server keeps answering while monitoring is off, so it can be switched back on.
        assertTrue(get("/api/status").head.startsWith("HTTP/1.0 200"));
        Resp on = post("/api/monitoring", "on=true", "X-MotionCam-Action: monitoring");
        assertEquals("{\"ok\":true,\"monitoring\":true}", new String(on.body, StandardCharsets.UTF_8));
        assertTrue(monitoringOn);
    }

    @Test
    public void theNetworkSwitchNeverAsksForTheKioskPin() throws IOException {
        // The PIN guards the device's own button only; a leftover pin field (an older page) is ignored.
        Resp off = post("/api/monitoring", "on=false", "X-MotionCam-Action: monitoring");
        assertTrue(off.head, off.head.startsWith("HTTP/1.0 200"));
        assertFalse(monitoringOn);
        Resp on = post("/api/monitoring", "on=true&pin=0000", "X-MotionCam-Action: monitoring");
        assertTrue(on.head, on.head.startsWith("HTTP/1.0 200"));
        assertTrue(monitoringOn);
    }

    @Test
    public void theOldHeaderNameStillWorksForViewersSetUpBeforeTheRename() throws IOException {
        Resp off = post("/api/monitoring", "on=false", "X-Z4-Action: monitoring");
        assertTrue(off.head, off.head.startsWith("HTTP/1.0 200"));
        assertFalse(monitoringOn);
        // The header still has to match the action: a delete header does not switch monitoring.
        assertTrue(post("/api/monitoring", "on=true", "X-Z4-Action: delete").head.startsWith("HTTP/1.0 403"));
        assertTrue(post("/api/monitoring", "on=true", "X-MotionCam-Action: delete").head.startsWith("HTTP/1.0 403"));
    }

    @Test
    public void monitoringSwitchNeedsHeaderAndValidValue() throws IOException {
        assertTrue(post("/api/monitoring", "on=false").head.startsWith("HTTP/1.0 403"));
        assertTrue(post("/api/monitoring", "on=maybe", "X-MotionCam-Action: monitoring").head.startsWith("HTTP/1.0 400"));
        assertTrue(monitoringOn);
    }

    private String startVideo(String... headers) throws IOException {
        java.util.List<String> all = new java.util.ArrayList<>(java.util.Arrays.asList(headers));
        all.add("X-MotionCam-Action: live");
        Resp r = post("/api/live", "", all.toArray(new String[0]));
        assertTrue(r.head, r.head.startsWith("HTTP/1.0 200"));
        String json = new String(r.body, StandardCharsets.UTF_8);
        int from = json.indexOf("/live/");
        return json.substring(from, json.indexOf('"', from));
    }

    private void feedVideo() {
        byte[] picture = new byte[300];
        for (int i = 0; i <= 60; i++) hub.hls.add(picture, i % 20 == 0, i * 100_000L);
    }

    @Test
    public void videoNeedsAnAddressFromTheButton() throws IOException {
        assertTrue(post("/api/live", "").head.startsWith("HTTP/1.0 403"));
        // Camera off: said at once.
        assertTrue(post("/api/live", "", "X-MotionCam-Action: live").head.startsWith("HTTP/1.0 503"));
        hub.hls.setAvailable(true);
        String url = startVideo();
        feedVideo();
        Resp list = get(url + "?t=1");
        assertTrue(list.head, list.head.startsWith("HTTP/1.0 200"));
        String text = new String(list.body, StandardCharsets.UTF_8);
        String segment = text.substring(text.indexOf("seg")).split("\n")[0];
        String base = url.substring(0, url.lastIndexOf('/') + 1);
        assertTrue(get(base + segment).head.startsWith("HTTP/1.0 200"));
        assertTrue(get(base + segment, "Range: bytes=0-1").head.startsWith("HTTP/1.0 206"));
        assertTrue(get("/live/index.m3u8").head.startsWith("HTTP/1.0 404"));
        assertTrue(get("/live/00000000000000000000000000000000/index.m3u8").head.startsWith("HTTP/1.0 404"));
    }

    @Test
    public void videoWithoutThePasswordOnlyWithAnAddressMadeWithIt() throws IOException {
        hub.hls.setAvailable(true);
        String lan = startVideo();
        useRemote();
        password = "secret";
        String auth = "Authorization: Basic " + java.util.Base64.getEncoder()
                .encodeToString("u:secret".getBytes(StandardCharsets.UTF_8));
        assertTrue(post("/api/live", "", "X-MotionCam-Action: live").head.startsWith("HTTP/1.0 401"));
        String url = startVideo(auth);
        feedVideo();
        assertTrue(get(url + "?t=1").head.startsWith("HTTP/1.0 200"));
        assertTrue(get(lan).head.startsWith("HTTP/1.0 401")); // made on the home network
        assertTrue(get("/live/00000000000000000000000000000000/index.m3u8").head.startsWith("HTTP/1.0 401"));
        // It opens nothing else.
        String base = url.substring(0, url.lastIndexOf('/') + 1);
        assertTrue(get(base + "other").head.startsWith("HTTP/1.0 401"));
        assertTrue(get(base + "../../api/status").head.startsWith("HTTP/1.0 401"));
        assertTrue(post(url, "").head.startsWith("HTTP/1.0 401"));
        password = "changed";
        assertTrue(get(url).head.startsWith("HTTP/1.0 401"));
    }

    @Test(timeout = 10_000)
    public void aRequestThatTricklesInIsCutOff() throws Exception {
        server.requestDeadlineMs = 500;
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", server.port())) {
            java.io.OutputStream out = s.getOutputStream();
            out.write("GET / HTTP/1.0\r\nX-Slow: ".getBytes(StandardCharsets.UTF_8));
            out.flush();
            long start = System.nanoTime();
            try {
                for (int i = 0; i < 80; i++) { // a byte every 100 ms never trips the read timeout
                    out.write('a');
                    out.flush();
                    Thread.sleep(100);
                }
                fail("the connection stayed open");
            } catch (IOException closed) {
                assertTrue(System.nanoTime() - start < 5_000_000_000L);
            }
        }
    }

    /** A page on a foreign name, re-pointed at this device, must get nothing from the LAN server. */
    @Test(timeout = 10_000)
    public void aForeignHostNameIsRefusedWithoutAPassword() throws Exception {
        assertTrue(statusFor("evil.example.com").contains(" 403 "));
        assertTrue(statusFor("evil.example.com:8080").contains(" 403 "));
        assertTrue(statusFor("192.168.1.20:8080").contains(" 200 "));
        assertTrue(statusFor("camera.local").contains(" 200 "));
        server.setHosts("cam.example.org", "mycam");
        assertTrue(statusFor("cam.example.org:8080").contains(" 200 "));
        assertTrue(statusFor("mycam.duckdns.org").contains(" 200 "));
    }

    private String statusFor(String host) throws IOException {
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", server.port())) {
            s.getOutputStream().write(("GET /api/recordings HTTP/1.0\r\nHost: " + host + "\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            return new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(),
                    StandardCharsets.UTF_8)).readLine();
        }
    }
}
