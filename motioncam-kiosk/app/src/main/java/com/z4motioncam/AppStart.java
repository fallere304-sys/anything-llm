package com.z4motioncam;

/** What counts as "the app was started", which puts monitoring on. Pure Java. */
final class AppStart {
    /** The kiosk's switch screen shown this soon after the process started goes straight on to monitoring. */
    static final long HANDOVER_MS = 2 * 60_000L;

    private final long startedAtMs;
    private boolean handedOver;

    /** @param startedAtMs monotonic time at which the process started */
    AppStart(long startedAtMs) {
        this.startedAtMs = startedAtMs;
    }

    /** The process has only just started. */
    boolean justStarted(long nowMs) {
        return nowMs - startedAtMs < HANDOVER_MS;
    }

    /** {@link #takeHandover} would still say yes (asking does not use it up). */
    boolean handoverPending(long nowMs) {
        return !handedOver && justStarted(nowMs);
    }

    /** True at most once per process: the switch screen is to give way to the status screen at once. */
    boolean takeHandover(long nowMs) {
        boolean take = !handedOver && nowMs - startedAtMs < HANDOVER_MS;
        handedOver = true;
        return take;
    }

    /** The status screen has been shown: a switch screen from now on was asked for and stays. */
    void monitoringShown() {
        handedOver = true;
    }

    /**
     * Whether a screen was opened by a person starting the app (its icon, or the installer's "open").
     * The app's own screens, alarms and the notification open it without these, so they leave a
     * "monitoring off" alone; so does a screen that Android only builds again.
     *
     * @param restored the screen is being built again from saved state
     */
    static boolean openedByPerson(String action, boolean launcherCategory, boolean restored) {
        return !restored && launcherCategory && "android.intent.action.MAIN".equals(action);
    }
}
