package com.z4motioncam;

/**
 * What the person is told about "every start goes to monitoring": that a manual off was cancelled,
 * and on the device's own screen that monitoring began (it comes up dark). Pure Java.
 */
final class StartNotice {
    /** A cancelled manual off stays on the screens this long, unless the switch is used before. */
    static final long SHOWN_MS = 24 * 3600_000L;

    private StartNotice() {
    }

    /** {@code atMs} while the notice is still to be shown, else 0. */
    static long shownSince(long atMs, long nowMs) {
        return atMs > 0 && nowMs - atMs < SHOWN_MS ? atMs : 0;
    }

    /** For the device screen and the journal. */
    static String cancelledText(long atMs) {
        return ServerClock.format("M/d HH:mm", atMs) + " にアプリが起動したため、手動の監視オフを解除して、監視オンに戻しました";
    }

    /**
     * The short message over the dark screen right after the app started.
     *
     * @param stopped why monitoring is not running (MonitorPolicy), null while it runs
     */
    static String toast(String stopped, boolean offCancelled) {
        String s = stopped == null ? "監視モードになりました" : "監視モードですが、いまはカメラを止めています: " + stopped;
        if (offCancelled) s += "\n手動の監視オフは解除しました";
        return s + "\n画面にさわると状態が見られます";
    }
}
