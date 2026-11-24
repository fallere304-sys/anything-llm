package com.z4motioncam;

import java.util.ArrayList;
import java.util.List;

/**
 * Lets an update installed from this app (the system installer is another app) get through the kiosk.
 * Pure logic; {@link Kiosk} does the Android calls.
 *
 * The installer's package is added to the lock-task allow-list and the "unknown sources" restriction is
 * lifted, both only for {@link #WINDOW_MS}.
 */
final class KioskUpdateGate {
    /** How long the kiosk stays open for an update. The install replaces the app, which ends it earlier. */
    static final long WINDOW_MS = 15 * 60_000L;
    /** A screen of this app coming back before this has passed does not end the window (the installer is still opening). */
    static final long GRACE_MS = 30_000L;

    enum Step {
        /** Not a kiosk: nothing to do. */
        NONE,
        /** Kiosk on: allow the installer and lift the restriction for the window. */
        WIDEN
    }

    private KioskUpdateGate() {}

    static Step stepFor(boolean kioskEnabled) {
        return kioskEnabled ? Step.WIDEN : Step.NONE;
    }

    /** This app first, then each installer package once (blank names and this app's own name are skipped). */
    static List<String> allowList(String self, List<String> installers) {
        List<String> out = new ArrayList<>();
        out.add(self);
        if (installers != null) {
            for (String p : installers) {
                if (p != null && !p.trim().isEmpty() && !out.contains(p)) out.add(p);
            }
        }
        return out;
    }

    /** True while the window lasts. An end further away than a whole window (the clock was set back) is over. */
    static boolean active(long now, long until) {
        return until > 0 && now < until && until - now <= WINDOW_MS;
    }

    /** A window was opened and has run out (or was cut short by the clock): the kiosk must be closed again. */
    static boolean expired(long now, long until) {
        return until > 0 && !active(now, until);
    }

    /**
     * The installer was dismissed (or never came): one of this app's screens is back in front after the
     * grace period, so the window can end now instead of waiting for its time to run out.
     */
    static boolean endEarly(long now, long startedAt, long until) {
        return active(now, until) && startedAt > 0 && now - startedAt >= GRACE_MS;
    }
}
