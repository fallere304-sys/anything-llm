package com.z4motioncam;

/**
 * The temporary release of the kiosk ("一時解除"): lasts {@link #DURATION_MS}, then the kiosk comes
 * back. Pure logic with the time passed in (wall-clock, so it survives a restart); the caller
 * persists {@link #until()}.
 */
final class KioskRelease {
    static final long DURATION_MS = 10 * 60_000L;

    private long until;

    KioskRelease(long until) {
        this.until = until;
    }

    long until() {
        return until;
    }

    void start(long now) {
        until = now + DURATION_MS;
    }

    void clear() {
        until = 0;
    }

    /** True while the release lasts. An end further away than {@link #DURATION_MS} (the clock was set back) is over. */
    boolean active(long now) {
        return until > 0 && now < until && until - now <= DURATION_MS;
    }

    /** A release was started and has run out (or was cut short by the clock), so the kiosk must come back. */
    boolean expired(long now) {
        return until > 0 && !active(now);
    }

    long remainingMs(long now) {
        return active(now) ? until - now : 0;
    }
}
