package com.z4motioncam;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The camera list of the viewer, from the setting text: one camera per line (or separated by ";"),
 * {@code name=address}. The address is {@code host} or {@code host:port} (default port 8080) of a
 * camera on the home network; {@code self} means this tablet's own camera (reached inside the app,
 * not over the network). This list is the only set of places the viewer ever connects to.
 */
final class ViewerCameras {
    static final int MAX_CAMERAS = 8;
    static final int DEFAULT_PORT = 8080;
    static final String SELF = "self";

    static final class Cam {
        final String id;
        final String name;
        /** Host name or IPv4 literal; null for this tablet's own camera. */
        final String host;
        final int port;

        Cam(String id, String name, String host, int port) {
            this.id = id;
            this.name = name;
            this.host = host;
            this.port = port;
        }

        boolean self() {
            return host == null;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Cam)) return false;
            Cam c = (Cam) o;
            return id.equals(c.id) && name.equals(c.name) && port == c.port && (host == null ? c.host == null : host.equals(c.host));
        }

        @Override
        public int hashCode() {
            return id.hashCode() * 31 + name.hashCode();
        }
    }

    static final class Result {
        final List<Cam> cams = new ArrayList<>();
        /** Message for the person, or null when the list is valid. */
        String error;
    }

    private ViewerCameras() {}

    /** @param ownPort this app's own HTTP port (an address pointing at it means "self") */
    static Result parse(String text, int ownPort) {
        return parse(text, ownPort, false);
    }

    /** @param allowLoopback tests only: lets a camera on 127.0.0.1 stand in for one on the network */
    static Result parse(String text, int ownPort, boolean allowLoopback) {
        Result r = new Result();
        if (text == null) return r;
        int n = 0;
        for (String raw : text.split("[\\r\\n;]+")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (++n > MAX_CAMERAS) {
                r.error = "カメラは " + MAX_CAMERAS + " 台までです";
                return r;
            }
            String name;
            String addr;
            int eq = line.indexOf('=');
            if (eq >= 0) {
                name = line.substring(0, eq).trim();
                addr = line.substring(eq + 1).trim();
            } else {
                name = "";
                addr = line;
            }
            if (addr.isEmpty()) {
                r.error = "カメラのアドレスが空です: " + line;
                return r;
            }
            if (name.isEmpty()) name = addr.equalsIgnoreCase(SELF) ? "このタブレット" : addr;
            if (name.length() > 30) {
                r.error = "カメラの名前は30文字までです: " + name;
                return r;
            }
            for (int i = 0; i < name.length(); i++) {
                if (Character.isISOControl(name.charAt(i))) {
                    r.error = "カメラの名前に使えない文字があります";
                    return r;
                }
            }
            Cam c = parseOne("c" + n, name, addr, ownPort, allowLoopback);
            if (c == null) {
                r.error = "カメラのアドレスが正しくありません（家の中の機器の IP アドレス、または機器名を「192.168.10.21:8080」のように書いてください）: " + addr;
                return r;
            }
            for (Cam o : r.cams) {
                if (o.self() && c.self() || (!o.self() && !c.self() && o.host.equals(c.host) && o.port == c.port)) {
                    r.error = "同じカメラが二重に登録されています: " + addr;
                    return r;
                }
            }
            r.cams.add(c);
        }
        return r;
    }

    private static Cam parseOne(String id, String name, String addr, int ownPort, boolean allowLoopback) {
        String a = addr.toLowerCase(Locale.US);
        if (a.equals(SELF) || a.equals("自分")) return new Cam(id, name, null, 0);
        String host = a;
        int port = DEFAULT_PORT;
        int colon = a.lastIndexOf(':');
        if (colon >= 0) {
            host = a.substring(0, colon);
            String p = a.substring(colon + 1);
            if (!p.matches("[0-9]{1,5}")) return null;
            port = Integer.parseInt(p);
            if (port < 1 || port > 65535) return null;
        }
        if (host.isEmpty() || host.length() > 253 || !host.matches("[a-z0-9.-]+")) return null;
        int[] v4 = NetUtil.parseV4(host);
        if (v4 != null) {
            if (v4[0] == 127) {
                if (port == ownPort) return new Cam(id, name, null, 0); // this app itself
                return allowLoopback ? new Cam(id, name, host, port) : null; // other local services are not cameras
            }
            return NetUtil.isPrivateV4(host) ? new Cam(id, name, host, port) : null; // never a public address
        }
        if (host.equals("localhost")) return port == ownPort ? new Cam(id, name, null, 0) : null;
        if (host.startsWith(".") || host.startsWith("-") || host.endsWith("-") || host.contains("..")) return null;
        // A name: short (mypc) or a home-network suffix. Where it points is checked again at connection time.
        boolean home = !host.contains(".") || host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home.arpa")
                || host.endsWith(".internal");
        return home ? new Cam(id, name, host, port) : null;
    }

    /** The camera with this id, or null. */
    static Cam find(List<Cam> cams, String id) {
        for (Cam c : cams) {
            if (c.id.equals(id)) return c;
        }
        return null;
    }
}
