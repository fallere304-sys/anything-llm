package com.z4motioncam;

import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;

/** Immutable snapshot of the user settings. Compare snapshots with {@link #equals} to detect changes. */
final class AppSettings {
    /** Backlight turns off after this much time without touch (requirement: 30 s). */
    static final long DIM_TIMEOUT_MS = 30_000L;

    final int width;
    final int height;
    final int fps;
    final int rotation;
    final int sensitivity;
    /** "motion" = record on any motion (default); "person" = record only while a person is judged to be in view. */
    final String detectMode;
    /** Person mode strictness 1 (strict) .. 3 (loose). */
    final int personSens;
    final int postRecordSec;
    final int segmentMin;
    /** Burn the date and time into recordings. */
    final boolean timestamp;
    final boolean useSdCard;
    final long minFreeBytes;
    final int port;
    final String password;
    final boolean autostart;
    /** Bring the app back to the front, screen on and dark, when it is hidden or the screen sleeps. */
    final boolean keepFront;
    /** Switch the panel off (not only dim it) 30 s after the last touch. */
    final boolean screenOff;
    final boolean remoteEnabled;
    final int remotePort;
    final boolean upnp;
    /** DuckDNS sub-domain without ".duckdns.org"; empty when unused. */
    final String ddnsDomain;
    final String ddnsToken;
    /** Global IP or host name to show in the outside URL; empty = use what the router reports. */
    final String externalHost;
    /** Get a Let's Encrypt certificate for the DuckDNS name (agrees to the CA's terms). */
    final boolean acme;
    /** "camera" = watch and record only (default); "viewer" = viewer only, no camera; "both" = camera and viewer. */
    final String appMode;
    /** Camera list of the viewer, one "name=address" per line (see {@link ViewerCameras}). */
    final String viewerCameras;
    /** Minutes the other cameras' clocks are ahead of UTC (Japan 540). */
    final int viewerTzMin;
    /** Seconds between refreshes of the recording index while a viewer page is open. */
    final int viewerPollSec;

    static final String MODE_CAMERA = "camera";
    static final String MODE_VIEWER = "viewer";
    static final String MODE_BOTH = "both";

    private AppSettings(SharedPreferences p, String defaultExternalHost) {
        int[] res = parseResolution(p.getString("resolution", "640x480"));
        width = res[0];
        height = res[1];
        fps = clamp(parseInt(p.getString("fps", "10"), 10), 1, 30);
        rotation = (parseInt(p.getString("rotation", "0"), 0) / 90 % 4) * 90;
        sensitivity = clamp(parseInt(p.getString("sensitivity", "2"), 2), 1, 3);
        detectMode = "person".equals(p.getString("detect_mode", "motion")) ? "person" : "motion";
        personSens = clamp(parseInt(p.getString("person_sens", "2"), 2), 1, 3);
        postRecordSec = clamp(parseInt(p.getString("post_record_sec", "10"), 10), 1, 600);
        // 0 = no split: one file per motion event (see CameraPipeline for the size safety limit).
        segmentMin = clamp(parseInt(p.getString("segment_min", "0"), 0), 0, 60);
        timestamp = p.getBoolean("timestamp", true);
        useSdCard = p.getBoolean("use_sd", true);
        minFreeBytes = clamp(parseInt(p.getString("min_free_mb", "500"), 500), 100, 100_000) * 1024L * 1024L;
        port = clamp(parseInt(p.getString("port", "8080"), 8080), 1024, 65535);
        password = PasswordHash.isHashed(p.getString("password", "")) || p.getString("password", "").isEmpty()
                ? p.getString("password", "") : migratePassword(p);
        autostart = p.getBoolean("autostart", true);
        keepFront = p.getBoolean("keep_front", true);
        screenOff = p.getBoolean("screen_off", false);
        remoteEnabled = p.getBoolean("remote_enabled", false);
        remotePort = clamp(parseInt(p.getString("remote_port", "8443"), 8443), 1024, 65535);
        upnp = p.getBoolean("upnp", true);
        String d = p.getString("ddns_domain", "").trim().toLowerCase(java.util.Locale.US);
        if (d.endsWith(".duckdns.org")) d = d.substring(0, d.length() - ".duckdns.org".length());
        ddnsDomain = d.matches("[a-z0-9-]{1,63}") ? d : "";
        ddnsToken = p.getString("ddns_token", "").trim();
        String h = p.getString("external_host", defaultExternalHost).trim();
        externalHost = h.matches("[A-Za-z0-9.:-]{1,253}") ? h : "";
        acme = p.getBoolean("acme", false);
        String m = p.getString("app_mode", MODE_CAMERA);
        appMode = MODE_VIEWER.equals(m) || MODE_BOTH.equals(m) ? m : MODE_CAMERA;
        viewerCameras = p.getString("viewer_cameras", DEFAULT_VIEWER_CAMERAS);
        viewerTzMin = clamp(parseInt(p.getString("viewer_tz_min", "540"), 540), -720, 840);
        viewerPollSec = clamp(parseInt(p.getString("viewer_poll_sec", "30"), 30), 10, 600);
    }

    static final String DEFAULT_VIEWER_CAMERAS = "このタブレット=self";

    /** A clear-text password (from an older version or typed on the phone) is stored as a hash from now on. */
    private static String migratePassword(SharedPreferences p) {
        String hashed = PasswordHash.hash(p.getString("password", ""));
        p.edit().putString("password", hashed).apply();
        return hashed;
    }

    /** True when this tablet films and records (modes camera and both). */
    boolean cameraEnabled() {
        return !MODE_VIEWER.equals(appMode);
    }

    /** True when the viewer pages are served (modes viewer and both). */
    boolean viewerEnabled() {
        return !MODE_CAMERA.equals(appMode);
    }


    static AppSettings load(Context context) {
        return new AppSettings(PreferenceManager.getDefaultSharedPreferences(context),
                context.getString(R.string.default_external_host));
    }

    boolean personMode() {
        return "person".equals(detectMode);
    }

    boolean ddnsConfigured() {
        return !ddnsDomain.isEmpty() && !ddnsToken.isEmpty();
    }

    /** Changed-area ratio (0..1) above which a frame counts as motion. */
    float motionAreaThreshold() {
        switch (sensitivity) {
            case 3: return 0.005f;
            case 1: return 0.04f;
            default: return 0.015f;
        }
    }

    /** "WxH" from the resolution list; anything else falls back to 640x480. */
    static int[] parseResolution(String s) {
        String[] allowed = {"320x240", "640x480", "960x720", "1280x720", "1280x960", "1920x1080"};
        for (String a : allowed) {
            if (a.equals(s)) {
                String[] wh = a.split("x");
                return new int[] {Integer.parseInt(wh[0]), Integer.parseInt(wh[1])};
            }
        }
        return new int[] {640, 480};
    }

    int bitrate() {
        // Low bitrates keep the encoder and storage writes cheap; enough for a mostly static scene.
        int pixels = width * height;
        int base = pixels <= 320 * 240 ? 400_000
                : pixels <= 640 * 480 ? 1_000_000
                : pixels <= 1280 * 720 ? 2_000_000
                : pixels <= 1280 * 960 ? 2_500_000 : 4_000_000;
        float scale = Math.max(0.5f, Math.min(2f, fps / 10f));
        return Math.round(base * scale);
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (RuntimeException e) {
            return def;
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof AppSettings)) return false;
        AppSettings s = (AppSettings) o;
        return width == s.width && height == s.height && fps == s.fps && rotation == s.rotation
                && sensitivity == s.sensitivity && detectMode.equals(s.detectMode) && personSens == s.personSens
                && postRecordSec == s.postRecordSec
                && segmentMin == s.segmentMin && timestamp == s.timestamp && useSdCard == s.useSdCard
                && minFreeBytes == s.minFreeBytes && port == s.port
                && password.equals(s.password) && autostart == s.autostart && keepFront == s.keepFront && screenOff == s.screenOff
                && remoteEnabled == s.remoteEnabled && remotePort == s.remotePort && upnp == s.upnp
                && ddnsDomain.equals(s.ddnsDomain) && ddnsToken.equals(s.ddnsToken)
                && externalHost.equals(s.externalHost) && acme == s.acme
                && appMode.equals(s.appMode) && viewerCameras.equals(s.viewerCameras) && viewerTzMin == s.viewerTzMin
                && viewerPollSec == s.viewerPollSec;
    }

    @Override
    public int hashCode() {
        return width * 31 + fps * 17 + port;
    }
}
