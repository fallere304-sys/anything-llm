package com.z4motioncam;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.net.ServerSocketFactory;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/**
 * Minimal HTTP/1.0 server for the LAN: web page, MJPEG live view, recordings with Range support.
 * Plain java.net so it has no dependencies; one short-lived thread per connection, capped.
 */
final class HttpServer {
    interface Backend {
        byte[] indexHtml();

        String statusJson();

        RecordingStore store();

        FrameHub frames();

        /** Password for the Internet-facing (HTTPS) server. The LAN server never asks for one. */
        String password();

        /** Run-time log: current session, past sessions (how they ended), battery samples. */
        String uptimeJson();

        /** Monitoring on/off (off = camera stopped, servers and dark screen kept). */
        boolean monitoring();

        void setMonitoring(boolean on);

        /** Settings form (groups, fields, current values; secrets only as "set"). */
        String settingsJson();

        /** Validates and saves changed settings; returns an error message or null. */
        String updateSettings(Map<String, String> changes);

        /** App update state (phase, versions, progress, last check) as a JSON object. */
        String updateJson();

        /** "check" / "download" / "install": returns null when started, otherwise a message for the person. */
        String updateAction(String action);

        /** Receives an APK pushed from the LAN; {@code code} is the one shown only on the phone's screen. */
        UpdatePush.Result acceptUpdate(String code, InputStream body, long length);
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");
    /** The viewer page keeps up to three live pictures open besides its other requests. */
    private static final int MAX_CONNECTIONS = 16;
    private static final int MAX_STREAMS = 3;
    /** Video segments sent at the same time: stalled players must not take the whole pool. */
    private static final int MAX_SEGMENT_SENDS = 6;
    /** The video live picture: /live/<ticket>/index.m3u8 and /live/<ticket>/seg<n>.ts. */
    private static final Pattern LIVE_PATH = Pattern.compile("/live/([0-9a-f]{32})/(?:index\\.m3u8|seg([0-9]{1,18})\\.ts)");
    private static final int READ_TIMEOUT_MS = 15_000;
    /**
     * The whole request (TLS handshake included) has to arrive within this time. The read timeout alone
     * lets a client that sends a byte now and then keep a connection for ever, without any password.
     */
    long requestDeadlineMs = 20_000L;
    private ScheduledExecutorService deadlines;
    private static final int MAX_BODY_BYTES = 256 * 1024;
    /** After refusing an upload, a body up to this size is read and dropped so the client sees the answer. */
    private static final long DRAIN_LIMIT = 2L * 1024 * 1024;
    /** The one POST whose body is streamed to the handler instead of being buffered (an APK). */
    static final String PUSH_PATH = "/api/update/push";
    private static final long MAX_ZIP_BYTES = 3_900_000_000L;

    private static final int MAX_AUTH_FAILURES = 5;
    private static final long AUTH_WINDOW_MS = 10 * 60_000L;
    private static final long AUTH_BLOCK_MS = 15 * 60_000L;
    /** Passwords that were verified (keyed by a digest of the Authorization header), so PBKDF2 runs once, not per request. */
    private final Set<String> verified = new HashSet<>();

    private final int port;
    private final Backend backend;
    private final ServerSocketFactory factory;
    /** LAN server: refuse connections that do not come from the home network. */
    private final boolean localOnly;
    /**
     * Internet-facing server: every request needs the password, and nothing is served while none
     * is set. The LAN server (false) never asks for a password.
     */
    private final boolean requirePassword;
    private final AuthLimiter limiter = new AuthLimiter(MAX_AUTH_FAILURES, AUTH_WINDOW_MS, AUTH_BLOCK_MS, AuthLimiter.SYSTEM);
    private volatile ViewerHandler viewer;
    /** The app's own names, accepted as Host besides addresses and local names (see {@link #setHosts}). */
    private volatile String externalHost = "";
    private volatile String ddnsDomain = "";
    /** Per server: an address made on the home network is worth nothing on the Internet-facing one. */
    private final LiveTickets tickets = new LiveTickets(LiveTickets.MONOTONIC);
    private int segmentSends;
    private final Set<Socket> sockets = new HashSet<>();
    private ServerSocket server;
    private ThreadPoolExecutor pool;
    private Thread acceptThread;
    private volatile boolean running;
    private int streams;

    HttpServer(int port, Backend backend) {
        this(port, backend, null, false, false);
    }

    HttpServer(int port, Backend backend, ServerSocketFactory factory, boolean localOnly, boolean requirePassword) {
        this.port = port;
        this.backend = backend;
        this.factory = factory;
        this.localOnly = localOnly;
        this.requirePassword = requirePassword;
    }

    /** The configured external host and DuckDNS name ("" when not set). */
    void setHosts(String externalHost, String ddnsDomain) {
        this.externalHost = externalHost;
        this.ddnsDomain = ddnsDomain;
    }

    /** Serves the viewer under /viewer/ (null = not served). */
    void setViewer(ViewerHandler v) {
        viewer = v;
    }

    int port() {
        return server != null ? server.getLocalPort() : port;
    }

    void start() throws IOException {
        server = factory == null ? new ServerSocket() : factory.createServerSocket();
        if (server instanceof SSLServerSocket) {
            // TLS 1.2+ only (Android 5-7 would otherwise also offer TLS 1.0/1.1).
            SSLServerSocket ssl = (SSLServerSocket) server;
            List<String> modern = new ArrayList<>();
            for (String p : ssl.getSupportedProtocols()) {
                if (p.equals("TLSv1.2") || p.equals("TLSv1.3")) modern.add(p);
            }
            if (!modern.isEmpty()) ssl.setEnabledProtocols(modern.toArray(new String[0]));
        }
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(port));
        pool = new ThreadPoolExecutor(0, MAX_CONNECTIONS, 30, TimeUnit.SECONDS,
                new SynchronousQueue<Runnable>());
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
        timer.setRemoveOnCancelPolicy(true);
        deadlines = timer;
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "http-accept");
        acceptThread.start();
    }

    void stop() {
        running = false;
        closeQuietly(server);
        synchronized (sockets) {
            for (Socket s : sockets) closeQuietly(s);
            sockets.clear();
        }
        if (pool != null) pool.shutdownNow();
        if (deadlines != null) deadlines.shutdownNow();
        if (acceptThread != null) {
            try {
                acceptThread.join(2000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void acceptLoop() {
        while (running) {
            final Socket s;
            try {
                s = server.accept();
            } catch (IOException e) {
                if (running) continue;
                return;
            }
            synchronized (sockets) {
                sockets.add(s);
            }
            try {
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        serve(s);
                    }
                });
            } catch (RuntimeException rejected) {
                // Not over TLS: writing would run the handshake here, and a silent client would
                // then stop all further connections from being accepted.
                if (!(s instanceof SSLSocket)) {
                    try {
                        writeSimple(s.getOutputStream(), 503, "text/plain", "busy\n".getBytes(UTF8), false);
                    } catch (IOException ignored) {
                        // client gone
                    }
                }
                release(s);
            }
        }
    }

    private void release(Socket s) {
        closeQuietly(s);
        synchronized (sockets) {
            sockets.remove(s);
        }
    }

    private void serve(final Socket s) {
        ScheduledFuture<?> deadline = null;
        try {
            if (localOnly && !NetUtil.isLocalAddress(s.getInetAddress())) return;
            s.setSoTimeout(READ_TIMEOUT_MS);
            s.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            deadline = deadlines.schedule(new Runnable() {
                @Override
                public void run() {
                    closeQuietly(s);
                }
            }, requestDeadlineMs, TimeUnit.MILLISECONDS);
            Request req = Request.read(in);
            if (req == null) return;
            deadline.cancel(false); // answers (live pictures, downloads) may take as long as they need
            handle(req, out, s.getInetAddress().getHostAddress());
            out.flush();
        } catch (IOException ignored) {
            // client disconnected or timed out
        } catch (RejectedExecutionException ignored) {
            // the server is stopping
        } finally {
            if (deadline != null) deadline.cancel(false);
            release(s);
        }
    }

    private void handle(Request req, OutputStream out, String clientIp) throws IOException {
        boolean head = "HEAD".equals(req.method);
        Matcher live = LIVE_PATH.matcher(req.path);
        boolean isLive = (head || "GET".equals(req.method)) && live.matches();
        // Without a password, a web page whose name was re-pointed at this device could use the
        // browser of someone at home to watch and to change settings (DNS rebinding). A browser
        // always sends Host; other programs may leave it out.
        String host = req.headers.get("host");
        ViewerHandler own = viewer;
        if (!requirePassword && host != null && !(own != null && own.handles(req.path)) // checks itself
                && !ViewerAccess.hostOk(host, externalHost, ddnsDomain)) {
            writeSimple(out, 403, "text/plain; charset=utf-8",
                    "このアドレス名では開けません。端末のIPアドレスで開いてください\n".getBytes(UTF8), head);
            return;
        }
        if (requirePassword) {
            String pw = backend.password();
            if (pw == null || pw.isEmpty()) {
                writeSimple(out, 403, "text/plain; charset=utf-8",
                        "パスワードが未設定のため外部からの接続を停止しています\n".getBytes(UTF8), head);
                return;
            }
            if (limiter.isBlocked(AuthLimiter.key(clientIp))) {
                writeSimple(out, 429, "text/plain; charset=utf-8",
                        "パスワードの誤りが続いたため一時的にブロックしています。15分後に再試行してください\n".getBytes(UTF8), head);
                return;
            }
            // The one thing served without the password (see LiveTickets). Neither counts as a
            // right nor as a wrong password.
            if (isLive && tickets.admits(live.group(1), pw, AuthLimiter.key(clientIp))) {
                serveLive(req, live, out, head);
                return;
            }
            String auth = req.headers.get("authorization");
            if (!authorized(auth, pw)) {
                if (auth != null) limiter.fail(AuthLimiter.key(clientIp));
                String h = "HTTP/1.0 401 Unauthorized\r\n"
                        + "WWW-Authenticate: Basic realm=\"MotionCam Kiosk\", charset=\"UTF-8\"\r\n"
                        + "Content-Length: 0\r\nConnection: close\r\n\r\n";
                out.write(h.getBytes(UTF8));
                return;
            }
            limiter.clear(AuthLimiter.key(clientIp));
        }
        ViewerHandler v = viewer;
        if (v != null && v.handles(req.path)) {
            v.handle(req, out, java.net.InetAddress.getByName(clientIp), requirePassword);
            return;
        }
        if (isLive) {
            if (tickets.valid(live.group(1), backend.password())) serveLive(req, live, out, head);
            else writeSimple(out, 404, "text/plain", "expired\n".getBytes(UTF8), head);
            return;
        }
        if ("POST".equals(req.method) && req.path.equals("/api/live")) {
            handleLiveStart(req, out, AuthLimiter.key(clientIp));
            return;
        }
        if ("POST".equals(req.method)) {
            handlePost(req, out);
            return;
        }
        if (!"GET".equals(req.method) && !head) {
            writeSimple(out, 405, "text/plain", "method not allowed\n".getBytes(UTF8), head);
            return;
        }

        String path = req.path;
        if (path.equals("/") || path.equals("/index.html")) {
            writeSimple(out, 200, "text/html; charset=utf-8", backend.indexHtml(), head);
        } else if (path.equals("/api/status")) {
            writeSimple(out, 200, "application/json; charset=utf-8",
                    backend.statusJson().getBytes(UTF8), head);
        } else if (path.equals("/api/settings")) {
            writeSimple(out, 200, "application/json; charset=utf-8", backend.settingsJson().getBytes(UTF8), head);
        } else if (path.equals("/api/update")) {
            writeSimple(out, 200, "application/json; charset=utf-8", backend.updateJson().getBytes(UTF8), head);
        } else if (path.equals("/api/uptime")) {
            writeSimple(out, 200, "application/json; charset=utf-8", backend.uptimeJson().getBytes(UTF8), head);
        } else if (path.equals("/api/recordings")) {
            writeSimple(out, 200, "application/json; charset=utf-8",
                    recordingsJson(backend.store(), backend.store().list()).getBytes(UTF8), head);
        } else if (path.equals("/snapshot.jpg")) {
            serveSnapshot(out, head);
        } else if (path.equals("/stream.mjpg")) {
            serveMjpeg(out, head);
        } else if (path.startsWith("/thumb/")) {
            File t = backend.store().thumb(path.substring("/thumb/".length()));
            if (t == null) {
                writeSimple(out, 404, "text/plain", "not found\n".getBytes(UTF8), head);
            } else {
                byte[] jpg = readFile(t);
                String h = "HTTP/1.0 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: " + jpg.length
                        + "\r\nCache-Control: max-age=86400\r\nConnection: close\r\n\r\n";
                out.write(h.getBytes(UTF8));
                if (!head) out.write(jpg);
            }
        } else if (path.startsWith("/rec/")) {
            File f = backend.store().find(path.substring("/rec/".length()));
            if (f == null) {
                writeSimple(out, 404, "text/plain", "not found\n".getBytes(UTF8), head);
            } else {
                serveFile(out, f, req.headers.get("range"), "download".equals(req.query.get("dl")), head);
            }
        } else {
            writeSimple(out, 404, "text/plain", "not found\n".getBytes(UTF8), head);
        }
    }

    /**
     * The custom header that marks a deliberate action. The old name (X-Z4-Action, from before the
     * product was renamed) is still accepted, so a Google Apps Script viewer that was set up earlier keeps working.
     */
    private static String action(Request req) {
        String v = req.headers.get("x-motioncam-action");
        return v != null ? v : req.headers.get("x-z4-action");
    }

    private void handleUpdatePush(final Request req, OutputStream out) throws IOException {
        // Same cross-origin protection as the other actions (see /api/delete below).
        if (!"update".equals(action(req))) {
            writeSimple(out, 403, "text/plain", "forbidden\n".getBytes(UTF8), false);
            return;
        }
        if (requirePassword) {
            // Over the Internet nobody can read the code on the phone's screen, and the installer needs
            // someone at the phone anyway: pushing an update is LAN-only (even with the password).
            writeJson(out, 403, UpdatePush.Result.fail(403,
                    "外出先（HTTPS）からは更新を送れません。家の Wi-Fi につないだブラウザから行ってください").json());
            return;
        }
        final long len = req.contentLength;
        final long[] used = {0};
        InputStream counted = new InputStream() {
            @Override
            public int read() throws IOException {
                int b = req.in.read();
                if (b >= 0) used[0]++;
                return b;
            }

            @Override
            public int read(byte[] buf, int off, int n) throws IOException {
                int r = req.in.read(buf, off, n);
                if (r > 0) used[0] += r;
                return r;
            }
        };
        String code = req.headers.get("x-motioncam-code");
        if (code == null) code = req.headers.get("x-z4-code"); // old name, before the rename
        UpdatePush.Result r = backend.acceptUpdate(code, counted, len);
        long left = len - used[0];
        if (!r.ok && left > 0 && left <= DRAIN_LIMIT) {
            byte[] sink = new byte[8192];
            try {
                while (left > 0) {
                    int n = req.in.read(sink, 0, (int) Math.min(sink.length, left));
                    if (n < 0) break;
                    left -= n;
                }
            } catch (IOException ignored) {
                // the client gave up
            }
        }
        writeJson(out, r.http, r.json());
    }

    private static void writeJson(OutputStream out, int code, String json) throws IOException {
        writeSimple(out, code, "application/json; charset=utf-8", json.getBytes(UTF8), false);
    }

    private void handlePost(Request req, OutputStream out) throws IOException {
        if (req.path.equals(PUSH_PATH)) {
            handleUpdatePush(req, out);
        } else if (req.body == null) {
            writeSimple(out, 413, "text/plain", "request too large\n".getBytes(UTF8), false);
        } else if (req.path.equals("/api/delete")) {
            // A custom header cannot be sent cross-origin without a CORS preflight, which this server
            // never approves, so other web pages cannot delete recordings through the viewer's browser.
            // (Not X-Requested-With: Android WebView-based browsers overwrite that one.)
            if (!"delete".equals(action(req))) {
                writeSimple(out, 403, "text/plain", "forbidden\n".getBytes(UTF8), false);
                return;
            }
            writeSimple(out, 200, "application/json; charset=utf-8",
                    deleteRecordings(splitNames(new String(req.body, UTF8))).getBytes(UTF8), false);
        } else if (req.path.equals("/api/monitoring")) {
            if (!"monitoring".equals(action(req))) {
                writeSimple(out, 403, "text/plain", "forbidden\n".getBytes(UTF8), false);
                return;
            }
            Map<String, String> form = parseForm(new String(req.body, UTF8));
            String on = form.get("on");
            if (!"true".equals(on) && !"false".equals(on)) {
                writeSimple(out, 400, "text/plain", "on=true|false\n".getBytes(UTF8), false);
                return;
            }
            // No kiosk PIN here: it guards the button on the device itself, not the network.
            backend.setMonitoring(Boolean.parseBoolean(on));
            writeSimple(out, 200, "application/json; charset=utf-8",
                    ("{\"ok\":true,\"monitoring\":" + backend.monitoring() + "}").getBytes(UTF8), false);
        } else if (req.path.equals("/api/settings")) {
            if (!"settings".equals(action(req))) {
                writeSimple(out, 403, "text/plain", "forbidden\n".getBytes(UTF8), false);
                return;
            }
            String error = backend.updateSettings(parseForm(new String(req.body, UTF8)));
            String json = error == null ? "{\"ok\":true}" : "{\"ok\":false,\"error\":" + jsonString(error) + "}";
            writeSimple(out, error == null ? 200 : 400, "application/json; charset=utf-8", json.getBytes(UTF8), false);
        } else if (req.path.equals("/api/update")) {
            // Same cross-origin protection as the other actions. Installing still needs a tap on the
            // phone's own installer screen, so this can only start the check / download / that screen.
            if (!"update".equals(action(req))) {
                writeSimple(out, 403, "text/plain", "forbidden\n".getBytes(UTF8), false);
                return;
            }
            String action = parseForm(new String(req.body, UTF8)).get("action");
            if (!"check".equals(action) && !"download".equals(action) && !"install".equals(action)) {
                writeSimple(out, 400, "text/plain", "action=check|download|install\n".getBytes(UTF8), false);
                return;
            }
            String msg = backend.updateAction(action);
            String json = "{\"ok\":" + (msg == null) + ",\"message\":" + (msg == null ? "null" : jsonString(msg)) + "}";
            writeSimple(out, 200, "application/json; charset=utf-8", json.getBytes(UTF8), false);
        } else if (req.path.equals("/api/zip")) {
            List<String> names = new ArrayList<>();
            for (String v : parseForm(new String(req.body, UTF8)).values()) names.addAll(splitNames(v));
            serveZip(out, names);
        } else {
            writeSimple(out, 404, "text/plain", "not found\n".getBytes(UTF8), false);
        }
    }

    /** Deletes finished recordings by name; returns {"deleted":[...],"failed":[...]}. */
    private String deleteRecordings(List<String> names) {
        StringBuilder deleted = new StringBuilder();
        StringBuilder failed = new StringBuilder();
        for (String name : names) {
            File f = backend.store().find(name);
            StringBuilder target = f != null && backend.store().deleteRecording(f) ? deleted : failed;
            if (target.length() > 0) target.append(',');
            target.append(jsonString(name));
        }
        return "{\"deleted\":[" + deleted + "],\"failed\":[" + failed + "]}";
    }

    /**
     * Streams the selected recordings as one ZIP. Entries are stored without compression (MP4 is
     * already compressed), so this costs almost no CPU on the phone.
     */
    private void serveZip(OutputStream out, List<String> names) throws IOException {
        List<File> files = new ArrayList<>();
        long total = 0;
        for (String n : names) {
            File f = backend.store().find(n);
            if (f != null && !files.contains(f)) {
                files.add(f);
                total += f.length();
            }
        }
        if (files.isEmpty()) {
            writeSimple(out, 400, "text/plain; charset=utf-8", "ファイルが選択されていません\n".getBytes(UTF8), false);
            return;
        }
        if (total > MAX_ZIP_BYTES) {
            // Android before 7.0 cannot write ZIP64, so a ZIP must stay under 4 GB.
            writeSimple(out, 413, "text/plain; charset=utf-8",
                    "選択したファイルの合計が大きすぎます（3.9GBまで）\n".getBytes(UTF8), false);
            return;
        }
        String zipName = "z4motioncam_" + ServerClock.format("yyyyMMdd_HHmmss", ServerClock.APP.now()) + ".zip";
        out.write(("HTTP/1.0 200 OK\r\nContent-Type: application/zip\r\n"
                + "Content-Disposition: attachment; filename=\"" + zipName + "\"\r\n"
                + "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").getBytes(UTF8));
        ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(out, 64 * 1024));
        zip.setLevel(Deflater.NO_COMPRESSION);
        byte[] buf = new byte[64 * 1024];
        for (File f : files) {
            InputStream in;
            try {
                in = new FileInputStream(f);
            } catch (IOException gone) {
                continue; // deleted meanwhile (e.g. by the storage rotation)
            }
            try {
                ZipEntry e = new ZipEntry(f.getName());
                e.setTime(ServerClock.zipEntryTime(f.lastModified(), TimeZone.getDefault()));
                zip.putNextEntry(e);
                int n;
                while ((n = in.read(buf)) > 0) zip.write(buf, 0, n);
                zip.closeEntry();
            } finally {
                in.close();
            }
        }
        zip.finish();
        zip.flush();
    }

    /** Splits a newline / comma separated list of names. */
    static List<String> splitNames(String s) {
        List<String> out = new ArrayList<>();
        for (String n : s.split("[\\r\\n,]+")) {
            String t = n.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    /** Parses an application/x-www-form-urlencoded body (repeated keys are joined with newlines). */
    static Map<String, String> parseForm(String body) {
        Map<String, String> m = new HashMap<>();
        for (String kv : body.split("&")) {
            if (kv.isEmpty()) continue;
            int e = kv.indexOf('=');
            String k = Request.decode(e >= 0 ? kv.substring(0, e) : kv);
            String v = e >= 0 ? Request.decode(kv.substring(e + 1)) : "";
            String prev = m.get(k);
            m.put(k, prev == null ? v : prev + "\n" + v);
        }
        return m;
    }

    static String jsonString(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c < 0x20) sb.append(String.format(Locale.US, "\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.append('"').toString();
    }

    private void serveSnapshot(OutputStream out, boolean head) throws IOException {
        FrameHub hub = backend.frames();
        hub.request(System.currentTimeMillis());
        FrameHub.Frame f;
        try {
            FrameHub.Frame cached = hub.latest();
            f = hub.await(cached == null ? -1 : cached.seq, 3000);
        } catch (InterruptedException e) {
            return;
        }
        if (f == null) {
            writeSimple(out, 503, "text/plain", "camera not ready\n".getBytes(UTF8), head);
        } else {
            writeSimple(out, 200, "image/jpeg", f.jpeg, head);
        }
    }

    /** A new address for the video live picture: one press of the button on the page. */
    private void handleLiveStart(Request req, OutputStream out, String client) throws IOException {
        // Same cross-origin protection as the other actions (see /api/delete below).
        if (!"live".equals(action(req))) {
            writeSimple(out, 403, "text/plain", "forbidden\n".getBytes(UTF8), false);
            return;
        }
        if (!backend.frames().hls.isAvailable()) {
            writeSimple(out, 503, "text/plain", "unavailable\n".getBytes(UTF8), false);
            return;
        }
        String id = tickets.issue(client, backend.password());
        writeJson(out, 200, "{\"url\":\"/live/" + id + "/index.m3u8\",\"minutes\":"
                + LiveTickets.LIFETIME_MS / 60_000L + "}");
    }

    private void serveLive(Request req, Matcher live, OutputStream out, boolean head) throws IOException {
        String number = live.group(2);
        if (number == null) {
            // Every start of a player has its own "t"; its reloads repeat it.
            servePlaylist(out, live.group(1) + req.query.get("t"), head);
        } else {
            serveSegment(out, Long.parseLong(number), req.headers.get("range"), head);
        }
    }

    private static final long PLAYLIST_WAIT_MS = 10_000L;

    private void servePlaylist(OutputStream out, String player, boolean head) throws IOException {
        if (head) { // asking about it must not start the encoder
            out.write(("HTTP/1.0 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\n"
                    + "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").getBytes(UTF8));
            return;
        }
        String list;
        try {
            list = backend.frames().hls.playlist(player, PLAYLIST_WAIT_MS);
        } catch (InterruptedException e) {
            return;
        }
        if (list == null) {
            writeSimple(out, 503, "text/plain", "camera not ready\n".getBytes(UTF8), false);
        } else {
            writeSimple(out, 200, "application/vnd.apple.mpegurl", list.getBytes(UTF8), false);
        }
    }

    /** iPhones ask for byte ranges of media, so these are answered. */
    private void serveSegment(OutputStream out, long number, String range, boolean head) throws IOException {
        synchronized (this) {
            if (segmentSends >= MAX_SEGMENT_SENDS) {
                writeSimple(out, 503, "text/plain", "busy\n".getBytes(UTF8), head);
                return;
            }
            segmentSends++;
        }
        try {
            byte[] data = backend.frames().hls.segment(number);
            if (data == null) writeSimple(out, 404, "text/plain", "not found\n".getBytes(UTF8), head);
            else sendSegment(out, data, range, head);
        } finally {
            synchronized (this) {
                segmentSends--;
            }
        }
    }

    private static void sendSegment(OutputStream out, byte[] data, String range, boolean head)
            throws IOException {
        long[] r = parseRange(range, data.length);
        if (r == null) {
            out.write(("HTTP/1.0 416 Range Not Satisfiable\r\nContent-Range: bytes */" + data.length
                    + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(UTF8));
            return;
        }
        int count = (int) (r[1] - r[0] + 1);
        String status = r[2] == 1 ? "HTTP/1.0 206 Partial Content\r\nContent-Range: bytes " + r[0] + "-" + r[1]
                + "/" + data.length + "\r\n" : "HTTP/1.0 200 OK\r\n";
        out.write((status + "Content-Type: video/mp2t\r\nAccept-Ranges: bytes\r\nCache-Control: no-store\r\n"
                + "Content-Length: " + count + "\r\nConnection: close\r\n\r\n").getBytes(UTF8));
        if (!head) out.write(data, (int) r[0], count);
    }

    private static final long LIVE_IDLE_END_MS = 20_000L;

    private void serveMjpeg(OutputStream out, boolean head) throws IOException {
        synchronized (this) {
            if (streams >= MAX_STREAMS) {
                writeSimple(out, 503, "text/plain", "too many viewers\n".getBytes(UTF8), head);
                return;
            }
            streams++;
        }
        FrameHub hub = backend.frames();
        hub.addClient();
        try {
            out.write(("HTTP/1.0 200 OK\r\n"
                    + "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n"
                    + "Cache-Control: no-cache, no-store\r\nPragma: no-cache\r\n"
                    + "Connection: close\r\n\r\n").getBytes(UTF8));
            out.flush();
            if (head) return;
            long seq = -1;
            long lastFrame = System.currentTimeMillis();
            while (running) {
                FrameHub.Frame f = hub.await(seq, 5000);
                if (f == null) {
                    // With the camera off nothing is written, so a viewer that left is never noticed:
                    // end the stream (the page asks again).
                    if (!running || System.currentTimeMillis() - lastFrame > LIVE_IDLE_END_MS) break;
                    continue;
                }
                lastFrame = System.currentTimeMillis();
                seq = f.seq;
                out.write(("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                        + f.jpeg.length + "\r\n\r\n").getBytes(UTF8));
                out.write(f.jpeg);
                out.write("\r\n".getBytes(UTF8));
                out.flush();
            }
        } catch (InterruptedException ignored) {
            // shutting down
        } finally {
            hub.removeClient();
            synchronized (this) {
                streams--;
            }
        }
    }

    static void serveFile(OutputStream out, File f, String range, boolean download,
                                  boolean head) throws IOException {
        long len = f.length();
        long[] r = parseRange(range, len);
        StringBuilder h = new StringBuilder();
        if (r == null) {
            h.append("HTTP/1.0 416 Range Not Satisfiable\r\nContent-Range: bytes */").append(len)
                    .append("\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
            out.write(h.toString().getBytes(UTF8));
            return;
        }
        long start = r[0];
        long end = r[1];
        boolean partial = r[2] == 1;
        long count = len == 0 ? 0 : end - start + 1;
        h.append(partial ? "HTTP/1.0 206 Partial Content\r\n" : "HTTP/1.0 200 OK\r\n")
                .append("Content-Type: video/mp4\r\n")
                .append("Accept-Ranges: bytes\r\n")
                .append("Content-Length: ").append(count).append("\r\n");
        if (partial) {
            h.append("Content-Range: bytes ").append(start).append('-').append(end).append('/')
                    .append(len).append("\r\n");
        }
        if (download) {
            h.append("Content-Disposition: attachment; filename=\"").append(f.getName()).append("\"\r\n");
        }
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes(UTF8));
        if (head || count == 0) return;

        RandomAccessFile raf = new RandomAccessFile(f, "r");
        try {
            raf.seek(start);
            byte[] buf = new byte[64 * 1024];
            long left = count;
            while (left > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                out.write(buf, 0, n);
                left -= n;
            }
        } finally {
            raf.close();
        }
    }

    /**
     * Parses a single {@code bytes=} range. Returns {start, end, explicit} where explicit is 1 if a
     * valid range header was given; the whole file when absent or unparseable; null if unsatisfiable.
     */
    static long[] parseRange(String header, long len) {
        long[] whole = {0, Math.max(0, len - 1), 0};
        if (header == null) return whole;
        String h = header.trim().toLowerCase(Locale.US);
        if (!h.startsWith("bytes=") || h.indexOf(',') >= 0) return whole;
        String spec = h.substring(6).trim();
        int dash = spec.indexOf('-');
        if (dash < 0) return whole;
        try {
            String a = spec.substring(0, dash).trim();
            String b = spec.substring(dash + 1).trim();
            long start;
            long end;
            if (a.isEmpty()) {
                if (b.isEmpty()) return whole;
                long suffix = Long.parseLong(b);
                if (suffix <= 0) return null;
                start = Math.max(0, len - suffix);
                end = len - 1;
            } else {
                start = Long.parseLong(a);
                end = b.isEmpty() ? len - 1 : Math.min(Long.parseLong(b), len - 1);
            }
            if (start >= len || start > end) return null;
            return new long[] {start, end, 1};
        } catch (NumberFormatException e) {
            return whole;
        }
    }

    /** The password from a Basic Authorization header (any user name), or null. */
    static String basicPassword(String header) {
        if (header == null) return null;
        String h = header.trim();
        if (!h.regionMatches(true, 0, "Basic ", 0, 6)) return null;
        byte[] decoded = Base64.decode(h.substring(6).trim());
        if (decoded == null) return null;
        String cred = new String(decoded, UTF8);
        int colon = cred.indexOf(':');
        return colon < 0 ? null : cred.substring(colon + 1);
    }

    /** Checks a header against the stored password: a PBKDF2 hash, or a clear-text one from an older version. */
    static boolean checkBasicAuth(String header, String stored) {
        String given = basicPassword(header);
        return given != null && !given.isEmpty() && PasswordHash.verify(stored, given);
    }

    private boolean authorized(String header, String stored) {
        if (!PasswordHash.isHashed(stored)) return checkBasicAuth(header, stored);
        String key;
        try {
            key = PasswordHash.hex(java.security.MessageDigest.getInstance("SHA-256").digest((stored + "|" + header).getBytes(UTF8)));
        } catch (java.security.GeneralSecurityException e) {
            return false;
        }
        synchronized (verified) {
            if (verified.contains(key)) return true;
        }
        if (!checkBasicAuth(header, stored)) return false;
        synchronized (verified) {
            if (verified.size() > 32) verified.clear();
            verified.add(key);
        }
        return true;
    }

    static String recordingsJson(RecordingStore store, List<File> files) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < files.size(); i++) {
            File f = files.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"name\":\"").append(f.getName()).append("\",\"size\":").append(f.length())
                    .append(",\"duration\":").append(store.durationMs(f))
                    .append(",\"modified\":").append(f.lastModified()).append('}');
        }
        return sb.append(']').toString();
    }

    static void writeSimple(OutputStream out, int code, String type, byte[] body,
                                    boolean head) throws IOException {
        String h = "HTTP/1.0 " + code + " " + reason(code) + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n";
        out.write(h.getBytes(UTF8));
        if (!head) out.write(body);
    }

    static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 409: return "Conflict";
            case 500: return "Internal Server Error";
            case 502: return "Bad Gateway";
            case 413: return "Payload Too Large";
            case 429: return "Too Many Requests";
            case 503: return "Service Unavailable";
            default: return "Status";
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
            // ignore
        }
    }

    /** Parsed request line and headers (header names lower-cased). */
    static final class Request {
        final String method;
        final String path;
        final Map<String, String> query;
        final Map<String, String> headers;
        /** Request body; empty when absent, null when larger than the limit. */
        final byte[] body;
        /** For POST {@link #PUSH_PATH} only: the body is not buffered but streamed from here. */
        final InputStream in;
        final long contentLength;

        private Request(String method, String path, Map<String, String> query,
                        Map<String, String> headers, byte[] body, InputStream in, long contentLength) {
            this.method = method;
            this.path = path;
            this.query = query;
            this.headers = headers;
            this.body = body;
            this.in = in;
            this.contentLength = contentLength;
        }

        static Request read(InputStream in) throws IOException {
            String line = readLine(in);
            if (line == null || line.isEmpty()) return null;
            String[] parts = line.split(" ");
            if (parts.length < 2) return null;
            Map<String, String> headers = new HashMap<>();
            for (int i = 0; i < 64; i++) {
                String h = readLine(in);
                if (h == null || h.isEmpty()) break;
                int c = h.indexOf(':');
                if (c > 0) headers.put(h.substring(0, c).trim().toLowerCase(Locale.US), h.substring(c + 1).trim());
            }
            String target = parts[1];
            Map<String, String> query = new HashMap<>();
            int q = target.indexOf('?');
            String rawPath = q >= 0 ? target.substring(0, q) : target;
            if (q >= 0) {
                for (String kv : target.substring(q + 1).split("&")) {
                    int e = kv.indexOf('=');
                    if (e > 0) query.put(decode(kv.substring(0, e)), decode(kv.substring(e + 1)));
                    else if (!kv.isEmpty()) query.put(decode(kv), "");
                }
            }
            String method = parts[0].toUpperCase(Locale.US);
            String path = decode(rawPath);
            if (method.equals("POST") && path.equals(PUSH_PATH)) {
                // An APK is bigger than the buffered-body limit: leave the body for the handler to stream.
                return new Request(method, path, query, headers, new byte[0], in, parseLength(headers.get("content-length")));
            }
            return new Request(method, path, query, headers, readBody(in, headers.get("content-length")), in, 0);
        }

        private static long parseLength(String contentLength) {
            try {
                return contentLength == null ? -1 : Long.parseLong(contentLength.trim());
            } catch (NumberFormatException e) {
                return -1;
            }
        }

        private static byte[] readBody(InputStream in, String contentLength) throws IOException {
            if (contentLength == null) return new byte[0];
            long len;
            try {
                len = Long.parseLong(contentLength.trim());
            } catch (NumberFormatException e) {
                return new byte[0];
            }
            if (len <= 0) return new byte[0];
            if (len > MAX_BODY_BYTES) return null;
            byte[] body = new byte[(int) len];
            int off = 0;
            while (off < body.length) {
                int n = in.read(body, off, body.length - off);
                if (n < 0) throw new SocketException("truncated body");
                off += n;
            }
            return body;
        }

        static String decode(String s) {
            try {
                return URLDecoder.decode(s, "UTF-8");
            } catch (Exception e) {
                return s;
            }
        }

        /** Reads a CRLF/LF terminated ASCII line, max 4 KB. */
        private static String readLine(InputStream in) throws IOException {
            StringBuilder sb = new StringBuilder();
            while (true) {
                int c = in.read();
                if (c < 0) return sb.length() == 0 ? null : sb.toString();
                if (c == '\n') break;
                if (c != '\r') sb.append((char) c);
                if (sb.length() > 4096) throw new SocketException("header too long");
            }
            return sb.toString();
        }
    }

    /** Tiny Base64 decoder (java.util.Base64 needs API 26; android.util.Base64 is not unit-testable). */
    static final class Base64 {
        private Base64() {}

        static byte[] decode(String s) {
            String t = s.replace("=", "");
            int outLen = t.length() * 3 / 4;
            byte[] out = new byte[outLen];
            int buf = 0;
            int bits = 0;
            int o = 0;
            for (int i = 0; i < t.length(); i++) {
                int v = value(t.charAt(i));
                if (v < 0) return null;
                buf = (buf << 6) | v;
                bits += 6;
                if (bits >= 8) {
                    bits -= 8;
                    if (o < outLen) out[o++] = (byte) (buf >> bits);
                }
            }
            return out;
        }

        private static int value(char c) {
            if (c >= 'A' && c <= 'Z') return c - 'A';
            if (c >= 'a' && c <= 'z') return c - 'a' + 26;
            if (c >= '0' && c <= '9') return c - '0' + 52;
            if (c == '+' || c == '-') return 62;
            if (c == '/' || c == '_') return 63;
            return -1;
        }
    }

    static byte[] readFile(File f) throws IOException {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            return readAll(in);
        } finally {
            in.close();
        }
    }

    /** Reads a whole stream (used for the bundled web page). */
    static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }
}
