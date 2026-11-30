package com.z4motioncam;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/**
 * This tablet's own camera, reached directly inside the app: no sockets, no HTTP, so it costs almost
 * nothing. Needs the camera to be on ({@code app_mode} camera or both).
 */
final class SelfLink implements CameraLink {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private final HttpServer.Backend backend;
    private final boolean available;

    SelfLink(HttpServer.Backend backend, boolean available) {
        this.backend = backend;
        this.available = available;
    }

    private void need() throws IOException {
        if (!available) throw new IOException("この端末のカメラは、アプリのモードがビューア専用のため使えません");
    }

    @Override
    public String statusJson() throws IOException {
        need();
        return backend.statusJson();
    }

    @Override
    public String recordingsJson() throws IOException {
        need();
        return HttpServer.recordingsJson(backend.store(), backend.store().list());
    }

    @Override
    public void serveRec(String name, String range, OutputStream out, boolean head) throws IOException {
        need();
        File f = backend.store().find(name);
        if (f == null) HttpServer.writeSimple(out, 404, "text/plain", "not found\n".getBytes(UTF8), head);
        else HttpServer.serveFile(out, f, range, false, head);
    }

    @Override
    public void serveThumb(String name, OutputStream out, boolean head) throws IOException {
        need();
        File t = backend.store().thumb(name);
        if (t == null) {
            HttpServer.writeSimple(out, 404, "text/plain", "not found\n".getBytes(UTF8), head);
            return;
        }
        byte[] jpg = HttpServer.readFile(t);
        HttpServer.writeSimple(out, 200, "image/jpeg", jpg, head);
    }

    @Override
    public void serveSnapshot(OutputStream out, boolean head) throws IOException {
        need();
        FrameHub hub = backend.frames();
        hub.request(System.currentTimeMillis());
        FrameHub.Frame f;
        try {
            FrameHub.Frame cached = hub.latest();
            f = hub.await(cached == null ? -1 : cached.seq, 3000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        if (f == null) HttpServer.writeSimple(out, 503, "text/plain", "camera not ready\n".getBytes(UTF8), head);
        else HttpServer.writeSimple(out, 200, "image/jpeg", f.jpeg, head);
    }

    @Override
    public void setMonitoring(boolean on, String pin) throws IOException {
        need();
        int gate = backend.checkMonitoringPin(pin); // the kiosk's own check, with its own failure count
        if (gate != 0) throw PinException.fromGate(gate);
        backend.setMonitoring(on);
    }

    @Override
    public List<String> delete(List<String> names) throws IOException {
        need();
        List<String> deleted = new ArrayList<>();
        for (String n : names) {
            File f = backend.store().find(n);
            if (f != null && backend.store().deleteRecording(f)) deleted.add(n);
        }
        return deleted;
    }

    @Override
    public FrameHub liveAcquire() throws IOException {
        need();
        FrameHub hub = backend.frames();
        hub.addClient();
        return hub;
    }

    @Override
    public void liveRelease() {
        backend.frames().removeClient();
    }

    @Override
    public boolean liveConnected() {
        return available && backend.frames().latest() != null;
    }

    @Override
    public int liveClients() {
        return backend.frames().clients();
    }

    @Override
    public void close() {
        // the service owns the hub
    }
}
