package com.z4motioncam;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Timer;
import java.util.TimerTask;

/**
 * Another camera on the home network, reached over plain HTTP at the address from the camera list.
 * Never redirects, never leaves the home network (the address it resolves to must be a private, link-local
 * or unique-local one), and only the camera's own recording, thumbnail, status, live and delete
 * functions are called. The live picture is one connection to the camera shared by all viewers.
 */
final class RemoteLink implements CameraLink {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int CONNECT_MS = 3_000;
    private static final int READ_MS = 10_000;
    /** The camera sends frames at least every second or two; silence for this long means it is gone. */
    private static final int LIVE_READ_MS = 15_000;
    private static final long LIVE_IDLE_CLOSE_MS = 3_000L;

    private final String host;
    private final int port;
    private final boolean allowLoopback;
    private final Timer timer;

    private final FrameHub hub = new FrameHub();
    private final Object liveLock = new Object();
    private int clients;
    private boolean running;
    private volatile boolean connected;
    private volatile boolean closed;
    private RawHttp.Response upstream;

    RemoteLink(String host, int port, Timer timer, boolean allowLoopback) {
        this.host = host;
        this.port = port;
        this.timer = timer;
        this.allowLoopback = allowLoopback;
    }

    /** The address to connect to: all addresses of the name must be on the home network. */
    private InetAddress resolve() throws IOException {
        InetAddress[] all = InetAddress.getAllByName(host);
        if (all.length == 0) throw new IOException("アドレスを引けません: " + host);
        for (InetAddress a : all) {
            boolean ok = NetUtil.isLocalAddress(a) && (allowLoopback || !a.isLoopbackAddress());
            if (!ok) throw new IOException("家の中のアドレスではないため接続しません: " + host);
        }
        return all[0];
    }

    private RawHttp.Response open(String method, String path, String[] headers, byte[] body, int readMs) throws IOException {
        return RawHttp.request(resolve(), port, host + ":" + port, method, path, headers, body, CONNECT_MS, readMs);
    }

    private String getText(String path) throws IOException {
        RawHttp.Response r = open("GET", path, null, null, READ_MS);
        try {
            if (r.status != 200) throw new IOException("カメラの応答 " + r.status);
            return r.text(8 * 1024 * 1024);
        } finally {
            r.close();
        }
    }

    @Override
    public String statusJson() throws IOException {
        return getText("/api/status");
    }

    @Override
    public String recordingsJson() throws IOException {
        return getText("/api/recordings");
    }

    @Override
    public void serveRec(String name, String range, OutputStream out, boolean head) throws IOException {
        String[] h = range == null ? null : new String[] {"Range: " + range.replaceAll("[\\r\\n]", "")};
        RawHttp.Response r = open(head ? "HEAD" : "GET", "/rec/" + name, h, null, READ_MS);
        try {
            if (r.status != 200 && r.status != 206 && r.status != 416) {
                HttpServer.writeSimple(out, r.status == 404 ? 404 : 502, "text/plain", ("camera answered " + r.status + "\n").getBytes(UTF8), head);
                return;
            }
            String type = r.headers.get("content-type");
            if (type == null || !(type.startsWith("video/mp4") || type.startsWith("video/webm"))) type = "video/mp4";
            StringBuilder sb = new StringBuilder(r.status == 200 ? "HTTP/1.0 200 OK\r\n" : r.status == 206
                    ? "HTTP/1.0 206 Partial Content\r\n" : "HTTP/1.0 416 Range Not Satisfiable\r\n");
            if (r.status != 416) sb.append("Content-Type: ").append(type).append("\r\n");
            String cl = r.headers.get("content-length");
            if (cl != null && cl.matches("[0-9]{1,12}")) sb.append("Content-Length: ").append(cl).append("\r\n");
            String cr = r.headers.get("content-range");
            if (cr != null && cr.matches("bytes [0-9*/ -]{1,60}")) sb.append("Content-Range: ").append(cr).append("\r\n");
            sb.append("Accept-Ranges: bytes\r\nConnection: close\r\n\r\n");
            out.write(sb.toString().getBytes(UTF8));
            if (head) return;
            copy(r.body, out, r.contentLength());
        } finally {
            r.close();
        }
    }

    private static void copy(InputStream in, OutputStream out, long limit) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long left = limit < 0 ? Long.MAX_VALUE : limit;
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) break;
            out.write(buf, 0, n);
            left -= n;
        }
    }

    @Override
    public void serveThumb(String name, OutputStream out, boolean head) throws IOException {
        serveJpeg("/thumb/" + name, out, head);
    }

    @Override
    public void serveSnapshot(OutputStream out, boolean head) throws IOException {
        serveJpeg("/snapshot.jpg", out, head);
    }

    private void serveJpeg(String path, OutputStream out, boolean head) throws IOException {
        RawHttp.Response r = open("GET", path, null, null, READ_MS);
        try {
            if (r.status != 200) {
                HttpServer.writeSimple(out, r.status == 404 ? 404 : 502, "text/plain", ("camera answered " + r.status + "\n").getBytes(UTF8), head);
                return;
            }
            long len = r.contentLength();
            if (len < 0 || len > 8 * 1024 * 1024) throw new IOException("unexpected image size");
            byte[] data = new byte[(int) len];
            int off = 0;
            while (off < data.length) {
                int n = r.body.read(data, off, data.length - off);
                if (n < 0) throw new IOException("truncated image");
                off += n;
            }
            HttpServer.writeSimple(out, 200, "image/jpeg", data, head);
        } finally {
            r.close();
        }
    }

    @Override
    public void setMonitoring(boolean on, String pin) throws IOException {
        String form = "on=" + on + (pin != null && !pin.isEmpty() ? "&pin=" + java.net.URLEncoder.encode(pin, "UTF-8") : "");
        RawHttp.Response r = open("POST", "/api/monitoring", new String[] {"X-Z4-Action: monitoring",
                "Content-Type: application/x-www-form-urlencoded"}, form.getBytes(UTF8), READ_MS);
        try {
            if (r.status == 401 || r.status == 429) throw PinException.fromAnswer(r.status, r.text(4096));
            if (r.status != 200) throw new IOException("カメラの応答 " + r.status);
        } finally {
            r.close();
        }
    }

    @Override
    public List<String> delete(List<String> names) throws IOException {
        List<String> deleted = new ArrayList<>();
        for (int i = 0; i < names.size(); i += 50) {
            StringBuilder body = new StringBuilder();
            for (String n : names.subList(i, Math.min(names.size(), i + 50))) body.append(n).append('\n');
            RawHttp.Response r = open("POST", "/api/delete", new String[] {"X-Z4-Action: delete", "Content-Type: text/plain"},
                    body.toString().getBytes(UTF8), 60_000);
            try {
                if (r.status != 200) throw new IOException("カメラの応答 " + r.status);
                JSONArray d = new JSONObject(r.text(1024 * 1024)).optJSONArray("deleted");
                for (int k = 0; d != null && k < d.length(); k++) deleted.add(d.getString(k));
            } catch (JSONException e) {
                throw new IOException("カメラの応答を読めません");
            } finally {
                r.close();
            }
        }
        return deleted;
    }

    // ---- live: one connection to the camera for everybody ----

    @Override
    public FrameHub liveAcquire() throws IOException {
        synchronized (liveLock) {
            if (closed) throw new IOException("closed");
            clients++;
            if (!running) {
                running = true;
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        liveLoop();
                    }
                }, "viewer-live-" + host);
                t.setDaemon(true);
                t.start();
            }
        }
        return hub;
    }

    @Override
    public void liveRelease() {
        synchronized (liveLock) {
            if (clients > 0) clients--;
            if (clients == 0) {
                try {
                    timer.schedule(new TimerTask() {
                        @Override
                        public void run() {
                            closeUpstreamIfIdle();
                        }
                    }, LIVE_IDLE_CLOSE_MS);
                } catch (IllegalStateException timerGone) {
                    closeUpstreamIfIdle(); // shutting down
                }
            }
        }
    }

    private void closeUpstreamIfIdle() {
        synchronized (liveLock) {
            if (clients == 0 && upstream != null) upstream.close(); // the reader sees the end and stops
        }
    }

    private void liveLoop() {
        long backoff = 1_000;
        while (true) {
            synchronized (liveLock) {
                if (clients == 0 || closed) {
                    running = false;
                    return;
                }
            }
            try {
                RawHttp.Response r = open("GET", "/stream.mjpg", null, null, LIVE_READ_MS);
                synchronized (liveLock) {
                    upstream = r;
                    if (clients == 0) r.close();
                }
                try {
                    if (r.status != 200) throw new IOException("カメラの応答 " + r.status);
                    MjpegReader reader = new MjpegReader(r.body);
                    byte[] jpeg;
                    while ((jpeg = reader.next()) != null) {
                        connected = true;
                        backoff = 1_000;
                        hub.publish(jpeg);
                    }
                } finally {
                    connected = false;
                    hub.clear();
                    r.close();
                    synchronized (liveLock) {
                        upstream = null;
                    }
                }
            } catch (IOException | RuntimeException e) {
                // camera unreachable or gone: wait and try again while somebody is watching
            }
            long until = System.currentTimeMillis() + backoff;
            backoff = Math.min(backoff * 2, 10_000);
            while (System.currentTimeMillis() < until) {
                synchronized (liveLock) {
                    if (clients == 0 || closed) break;
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    synchronized (liveLock) {
                        running = false;
                    }
                    return;
                }
            }
        }
    }

    @Override
    public boolean liveConnected() {
        return connected;
    }

    @Override
    public int liveClients() {
        synchronized (liveLock) {
            return clients;
        }
    }

    @Override
    public void close() {
        synchronized (liveLock) {
            closed = true;
            if (upstream != null) upstream.close();
        }
        hub.close();
    }

    @Override
    public String toString() {
        return String.format(Locale.US, "RemoteLink(%s:%d)", host, port);
    }
}
