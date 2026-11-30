package com.z4motioncam;

import java.util.Locale;
import java.util.Map;

/**
 * Request checks for the viewer pages: Host header (DNS rebinding) and CSRF. Pure functions.
 * (The password and the block after wrong passwords are handled by {@link HttpServer} for the whole
 * Internet-facing port; the home-network port never asks for a password.)
 */
final class ViewerAccess {
    private ViewerAccess() {}

    /**
     * The Host header must be an IP address, a short or local name, or the app's own external address
     * (the DuckDNS name or the configured host). A page on a foreign domain that is re-pointed at the
     * home network is refused, so it cannot read the viewer through the person's browser.
     */
    static boolean hostOk(String hostHeader, String externalHost, String ddnsDomain) {
        if (hostHeader == null || hostHeader.trim().isEmpty()) return false;
        String h = hostHeader.trim().toLowerCase(Locale.US);
        if (h.startsWith("[")) { // [v6]:port
            int end = h.indexOf(']');
            return end > 0 && h.substring(1, end).matches("[0-9a-f:.]+");
        }
        int colon = h.lastIndexOf(':');
        if (colon >= 0) {
            if (h.indexOf(':') != colon) return false; // bare IPv6 is not a valid Host value
            if (!h.substring(colon + 1).matches("[0-9]{1,5}")) return false;
            h = h.substring(0, colon);
        }
        if (h.isEmpty() || !h.matches("[a-z0-9.-]+")) return false;
        if (NetUtil.parseV4(h) != null) return true;
        if (!h.contains(".")) return true; // short name (mypc, tablet)
        if (!ddnsDomain.isEmpty() && h.equals(ddnsDomain.toLowerCase(Locale.US) + ".duckdns.org")) return true;
        if (!externalHost.isEmpty() && h.equals(externalHost.toLowerCase(Locale.US))) return true;
        for (String suffix : new String[] {".local", ".lan", ".home.arpa", ".internal"}) {
            if (h.endsWith(suffix)) return true;
        }
        return false;
    }

    /**
     * A change (POST) needs the custom action header, which a page on another site cannot send without a
     * CORS preflight that this server never approves, and an Origin (when the browser sends one) that is
     * this very host. {@code headers} has lower-case names.
     */
    static boolean csrfOk(String method, Map<String, String> headers) {
        if (!"POST".equals(method)) return true;
        String a = headers.get("x-z4-action");
        if (a == null || a.isEmpty()) a = headers.get("x-motioncam-action");
        if (a == null || a.isEmpty()) return false;
        String origin = headers.get("origin");
        if (origin == null) return true;
        String host = headers.get("host");
        if (host == null) return false;
        int i = origin.indexOf("://");
        if (i < 0 || !(origin.startsWith("http://") || origin.startsWith("https://"))) return false;
        return origin.substring(i + 3).equalsIgnoreCase(host.trim());
    }
}
