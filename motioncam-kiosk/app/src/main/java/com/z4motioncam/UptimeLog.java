package com.z4motioncam;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/**
 * Records how long monitoring ran and how it ended, including sudden power loss.
 *
 * <p>A sudden power-off leaves no chance to write "stopped at", so a heartbeat is written every
 * minute instead: the last heartbeat is when it stopped (within a minute). On the next start an
 * unfinished session is closed from that heartbeat. Comparing the phone's time-since-boot tells a
 * power loss (counter reset) from the app alone being killed (counter kept running).
 *
 * <p>Files (app-private): current.txt (open session, rewritten each minute), sessions.txt (finished
 * sessions), samples.txt (battery every 5 minutes, 7 days), events.txt (things that interrupt
 * monitoring: screen off, app sent to the back, camera restarts). Plain tab-separated text.
 */
final class UptimeLog {
    static final String END_STOP = "停止ボタン（アプリ停止）";
    static final String END_SHUTDOWN = "端末のシャットダウン・再起動（電源メニュー、電池切れ、過熱など）";
    static final String END_POWER_LOSS = "突然の電源断（シャットダウン通知なし）";
    static final String END_APP_KILLED = "アプリだけが強制終了（端末は動作継続）";
    static final String END_DAILY = "毎日05:00の自動再起動（正常な動作です）";

    static final long BEAT_MS = 60_000L;
    /**
     * After the power menu came up, "still alive" is written every {@link #MENU_STEP_MS} for this long:
     * a phone forced off by the held button is gone within that time.
     */
    static final long MENU_WATCH_MS = 30_000L;
    static final long MENU_STEP_MS = 5_000L;
    private static final int SAMPLE_EVERY_BEATS = 5;
    private static final int MAX_SAMPLES = 7 * 24 * 12;
    private static final int MAX_SESSIONS = 200;
    private static final int MAX_EVENTS = 500;
    private static final int EVENTS_SHOWN = 150;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    interface Clock {
        long wallMs();

        /** Monotonic time since the phone booted (SystemClock.elapsedRealtime). */
        long sinceBootMs();

        /** Differs after every restart of the phone; empty when the system does not tell. */
        String bootId();
    }

    /** A finished session, as far as the screens and the mail need it. */
    static final class Stop {
        final long endMs;
        final String reason;
        /** Until the next start of the app, -1 when the clock does not tell. */
        final long offMinutes;

        Stop(long endMs, String reason, long offMinutes) {
            this.endMs = endMs;
            this.reason = reason;
            this.offMinutes = offMinutes;
        }

        private String jsonFields() {
            return "\"who\":" + HttpServer.jsonString(EndReason.who(reason))
                    + ",\"cause\":" + HttpServer.jsonString(EndReason.cause(reason))
                    + ",\"off\":" + HttpServer.jsonString(EndReason.offText(offMinutes));
        }

        String json() {
            return "{\"at\":" + endMs + "," + jsonFields() + "}";
        }

        /** Two short lines for the device screen and the mail. */
        String text(String endTime) {
            return "前回の停止 " + endTime + "（停止していた時間 " + EndReason.offText(offMinutes) + "）\n"
                    + "人が端末を操作して切った？ " + EndReason.who(reason) + "・" + EndReason.cause(reason);
        }
    }

    /** Battery / load state at a heartbeat. */
    static final class Snapshot {
        int batteryPct = -1;
        float tempC = Float.NaN;
        int voltageMv = -1;
        /** e.g. 充電中 / 満充電 / 接続中・充電停止 / 未接続 */
        String power = "";
        /** e.g. 良好 / 過熱 */
        String health = "";
        String thermal = "";
        boolean recording;

        String[] fields() {
            return new String[] {String.valueOf(batteryPct), Float.isNaN(tempC) ? "" : String.valueOf(tempC),
                    String.valueOf(voltageMv), clean(power), clean(health), clean(thermal), recording ? "1" : "0"};
        }

        static Snapshot from(String[] f, int at) {
            Snapshot s = new Snapshot();
            if (f.length < at + 7) return s;
            s.batteryPct = parseInt(f[at], -1);
            s.tempC = f[at + 1].isEmpty() ? Float.NaN : parseFloat(f[at + 1]);
            s.voltageMv = parseInt(f[at + 2], -1);
            s.power = f[at + 3];
            s.health = f[at + 4];
            s.thermal = f[at + 5];
            s.recording = "1".equals(f[at + 6]);
            return s;
        }

        String json() {
            return "{\"battery\":" + batteryPct + ",\"tempC\":" + (Float.isNaN(tempC) ? "null" : String.valueOf(tempC))
                    + ",\"voltageMv\":" + voltageMv + ",\"power\":" + HttpServer.jsonString(power)
                    + ",\"health\":" + HttpServer.jsonString(health) + ",\"thermal\":" + HttpServer.jsonString(thermal)
                    + ",\"recording\":" + recording + "}";
        }
    }

    private final File current;
    private final File sessions;
    private final File samples;
    private final File events;
    private final Clock clock;

    private long startWall;
    private long startBoot;
    private int beats;
    private boolean open;
    private long lastDailyWall;
    /** Time since boot when the power menu last came up in this session, -1 when it did not. */
    private long menuBoot = -1;
    /** Likewise for the screen coming on by nothing known. */
    private long screenBoot = -1;
    private Stop previous;
    private Stop lastUnplanned;

    UptimeLog(File dir, Clock clock) {
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        this.current = new File(dir, "current.txt");
        this.sessions = new File(dir, "sessions.txt");
        this.samples = new File(dir, "samples.txt");
        this.events = new File(dir, "events.txt");
        this.clock = clock;
    }

    synchronized void begin(Snapshot now) {
        begin(now, false, false);
    }

    /**
     * Closes a session left open by a sudden stop, then starts a new one.
     *
     * @param updated the app is a different version than in that session
     * @param crashed the app noted a crash since then
     */
    synchronized void begin(Snapshot now, boolean updated, boolean crashed) {
        List<String> cur = readLines(current);
        if (!cur.isEmpty()) {
            String[] f = cur.get(0).split("\t", -1);
            if (f.length >= 4) {
                long prevStartWall = parseLong(f[0]);
                long prevStartBoot = parseLong(f[1]);
                long lastWall = parseLong(f[2]);
                long lastBoot = parseLong(f[3]);
                String prevBootId = f.length > 12 ? f[12] : "";
                // Without boot ids: the since-boot counter only goes back when the phone itself restarted.
                boolean rebooted = prevBootId.isEmpty() || clock.bootId().isEmpty()
                        ? clock.sinceBootMs() < lastBoot : !prevBootId.equals(clock.bootId());
                String reason = rebooted
                        ? EndReason.afterSilentStop(Snapshot.from(f, 4), f.length > 11 && "1".equals(f[11]),
                                f.length > 11 && "2".equals(f[11]))
                        : EndReason.appStopped(updated, crashed);
                // The end may be recorded already, with only the removal of this file lost in a power off.
                if (!recorded(prevStartWall)) {
                    appendSession(prevStartWall, lastWall, (lastBoot - prevStartBoot) / 60_000L, reason,
                            Snapshot.from(f, 4));
                }
            }
        }
        startWall = clock.wallMs();
        startBoot = clock.sinceBootMs();
        beats = 0;
        open = true;
        menuBoot = -1;
        screenBoot = -1;
        writeCurrent(now);
        trim(samples, MAX_SAMPLES);
        trim(sessions, MAX_SESSIONS);
        trim(events, MAX_EVENTS);
        lastDailyWall = 0;
        previous = null;
        lastUnplanned = null;
        List<String> ses = readLines(sessions);
        for (int i = 0; i < ses.size(); i++) {
            String[] f = ses.get(i).split("\t", -1);
            if (f.length < 4) continue;
            if (END_DAILY.equals(f[3])) lastDailyWall = parseLong(f[1]);
            previous = stop(ses, i);
            if (!EndReason.planned(f[3])) lastUnplanned = previous;
        }
    }

    /** Line {@code i} of the sessions; nothing ran from its end until the next one (or this one) started. */
    private Stop stop(List<String> ses, int i) {
        String[] f = ses.get(i).split("\t", -1);
        long end = parseLong(f[1]);
        long next = i + 1 < ses.size() ? parseLong(ses.get(i + 1).split("\t", -1)[0]) : startWall;
        return new Stop(end, f[3], next >= end ? (next - end) / 60_000L : -1);
    }

    /** How the session before this one ended, null when there is none. */
    synchronized Stop previousStop() {
        return previous;
    }

    /** The latest end that was not a planned restart, null when there is none. */
    synchronized Stop lastUnplannedStop() {
        return lastUnplanned;
    }

    /** The power menu came up: written at once, the power may go within seconds. */
    synchronized void powerMenuOpened(Snapshot now) {
        if (!open) return;
        menuBoot = clock.sinceBootMs();
        writeCurrent(now);
    }

    /** The screen came on and nothing known did it: it may have been the power button. */
    synchronized void screenCameOn(Snapshot now) {
        if (!open) return;
        screenBoot = clock.sinceBootMs();
        writeCurrent(now);
    }

    /** The screen came on for another reason after all (power connected or removed). */
    synchronized void forgetScreenOn(Snapshot now) {
        if (!open || screenBoot < 0) return;
        screenBoot = -1;
        writeCurrent(now);
    }

    /** Whether "still alive" records are still wanted after the power menu or the screen came up. */
    synchronized boolean watching() {
        return fresh(menuBoot) || fresh(screenBoot);
    }

    private boolean fresh(long atBoot) {
        return atBoot >= 0 && clock.sinceBootMs() - atBoot < MENU_WATCH_MS;
    }

    private boolean recorded(long start) {
        List<String> ses = readLines(sessions);
        return !ses.isEmpty() && ses.get(ses.size() - 1).startsWith(start + "\t");
    }

    /** An extra "still alive" record, without counting as a heartbeat. */
    synchronized void keepAlive(Snapshot now) {
        if (open) writeCurrent(now);
    }

    /** Time since the power menu came up, -1 when it did not in this session. */
    synchronized long menuAgoMs() {
        return menuBoot < 0 ? -1 : clock.sinceBootMs() - menuBoot;
    }

    /** When the last daily restart happened (server time), 0 when the records have none. */
    synchronized long lastDailyRestartMs() {
        return lastDailyWall;
    }

    /** Notes something that happened (e.g. "画面が消えました"); shown on the page, newest first. */
    synchronized void event(String text) {
        appendLine(events, clock.wallMs() + "\t" + clean(text));
    }

    /** Called every {@link #BEAT_MS}. */
    synchronized void beat(Snapshot now) {
        if (!open) return;
        writeCurrent(now);
        if (++beats % SAMPLE_EVERY_BEATS == 0) {
            appendLine(samples, join(prefix(clock.wallMs()), now.fields()));
        }
    }

    /** Clean end (stop button or phone shutdown notice). */
    synchronized void end(String reason, Snapshot now) {
        if (!open) return;
        open = false;
        appendSession(startWall, clock.wallMs(), minutes(), reason, now);
        //noinspection ResultOfMethodCallIgnored
        current.delete();
    }

    synchronized long startWallMs() {
        return startWall;
    }

    /** Minutes since this session started (monotonic, unaffected by clock changes). */
    synchronized long minutes() {
        return (clock.sinceBootMs() - startBoot) / 60_000L;
    }

    synchronized String json() {
        StringBuilder sb = new StringBuilder("{\"current\":{\"start\":").append(startWall)
                .append(",\"minutes\":").append(minutes()).append("},\"lastDaily\":").append(lastDailyWall)
                .append(",\"sessions\":[");
        List<String> ses = readLines(sessions);
        boolean first = true;
        for (int i = ses.size() - 1; i >= 0; i--) { // newest first
            String[] f = ses.get(i).split("\t", -1);
            if (f.length < 4) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"start\":").append(parseLong(f[0])).append(",\"end\":").append(parseLong(f[1]))
                    .append(",\"minutes\":").append(parseLong(f[2])).append(",\"reason\":")
                    .append(HttpServer.jsonString(f[3])).append(',').append(stop(ses, i).jsonFields())
                    .append(",\"planned\":").append(EndReason.planned(f[3])).append(",\"last\":").append(Snapshot.from(f, 4).json())
                    .append('}');
        }
        sb.append("],\"samples\":[");
        List<String> smp = readLines(samples);
        long since = clock.wallMs() - 24 * 3600_000L; // last 24 hours on the page
        first = true;
        for (int i = smp.size() - 1; i >= 0; i--) {
            String[] f = smp.get(i).split("\t", -1);
            long t = parseLong(f[0]);
            if (t < since) break;
            if (!first) sb.append(',');
            first = false;
            String snap = Snapshot.from(f, 1).json();
            sb.append("{\"t\":").append(t).append(',').append(snap.substring(1));
        }
        sb.append("],\"events\":[");
        List<String> ev = readLines(events);
        first = true;
        for (int i = ev.size() - 1, n = 0; i >= 0 && n < EVENTS_SHOWN; i--, n++) {
            String[] f = ev.get(i).split("\t", 2);
            if (f.length < 2) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"t\":").append(parseLong(f[0])).append(",\"text\":").append(HttpServer.jsonString(f[1])).append('}');
        }
        return sb.append("]}").toString();
    }

    // ---- files ----

    private void writeCurrent(Snapshot now) {
        String line = join(new String[] {String.valueOf(startWall), String.valueOf(startBoot),
                String.valueOf(clock.wallMs()), String.valueOf(clock.sinceBootMs())}, now.fields())
                + "\t" + (fresh(menuBoot) ? "1" : fresh(screenBoot) ? "2" : "0") + "\t" + clean(clock.bootId());
        File tmp = new File(current.getPath() + ".tmp");
        try {
            OutputStream out = new FileOutputStream(tmp);
            try {
                out.write((line + "\n").getBytes(UTF8));
                // Must survive a sudden power cut: push it to the storage chip, not just the cache.
                ((FileOutputStream) out).getFD().sync();
            } finally {
                out.close();
            }
            if (!tmp.renameTo(current)) throw new IOException("rename failed");
        } catch (IOException ignored) {
            // best effort; the previous heartbeat stays
        }
    }

    private void appendSession(long start, long end, long minutes, String reason, Snapshot last) {
        appendLine(sessions, join(new String[] {String.valueOf(start), String.valueOf(end),
                String.valueOf(Math.max(0, minutes)), reason}, last.fields()));
    }

    private static void appendLine(File f, String line) {
        try {
            FileOutputStream out = new FileOutputStream(f, true);
            try {
                out.write((line + "\n").getBytes(UTF8));
                out.getFD().sync();
            } finally {
                out.close();
            }
        } catch (IOException ignored) {
            // best effort
        }
    }

    private static void trim(File f, int maxLines) {
        List<String> lines = readLines(f);
        if (lines.size() <= maxLines) return;
        StringBuilder sb = new StringBuilder();
        for (String l : lines.subList(lines.size() - maxLines, lines.size())) sb.append(l).append('\n');
        File tmp = new File(f.getPath() + ".tmp");
        try {
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(sb.toString().getBytes(UTF8));
                out.getFD().sync();
            } finally {
                out.close();
            }
            if (!tmp.renameTo(f)) throw new IOException("rename failed");
        } catch (IOException ignored) {
            // keep the long file
        }
    }

    private static List<String> readLines(File f) {
        List<String> out = new ArrayList<>();
        if (!f.isFile()) return out;
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), UTF8));
            try {
                String l;
                while ((l = r.readLine()) != null) {
                    if (!l.isEmpty()) out.add(l);
                }
            } finally {
                r.close();
            }
        } catch (IOException ignored) {
            // treat as empty
        }
        return out;
    }

    private static String[] prefix(long wall) {
        return new String[] {String.valueOf(wall)};
    }

    private static String join(String[] a, String[] b) {
        StringBuilder sb = new StringBuilder();
        for (String s : a) sb.append(s).append('\t');
        for (int i = 0; i < b.length; i++) {
            if (i > 0) sb.append('\t');
            sb.append(b[i]);
        }
        return sb.toString();
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ');
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (RuntimeException e) {
            return def;
        }
    }

    private static float parseFloat(String s) {
        try {
            return Float.parseFloat(s.trim());
        } catch (RuntimeException e) {
            return Float.NaN;
        }
    }
}
