package com.z4motioncam;

import java.io.IOException;
import java.io.OutputStream;
import java.util.List;

/**
 * One camera as the viewer sees it: this tablet's own camera ({@link SelfLink}, reached inside the app)
 * or another camera on the home network ({@link RemoteLink}). Only the operations below exist, so the
 * viewer can never be made to fetch anything else.
 */
interface CameraLink {
    /** The camera's {@code /api/status} JSON. */
    String statusJson() throws IOException;

    /** The camera's {@code /api/recordings} JSON. */
    String recordingsJson() throws IOException;

    /** Writes a complete HTTP answer for a recording (Range supported). {@code name} is already checked. */
    void serveRec(String name, String range, OutputStream out, boolean head) throws IOException;

    void serveThumb(String name, OutputStream out, boolean head) throws IOException;

    void serveSnapshot(OutputStream out, boolean head) throws IOException;

    /**
     * Switches monitoring. The network needs no kiosk PIN; only version 1.17 cameras still ask for it
     * ({@code pin}, never stored here) and answer a missing or wrong one with a {@link PinException}.
     */
    void setMonitoring(boolean on, String pin) throws IOException;

    /** Deletes the recordings (names already checked); returns the names that were deleted. */
    List<String> delete(List<String> names) throws IOException;

    /**
     * Takes a share of the live picture (one upstream picture for everybody) and returns its frames. The
     * camera makes JPEGs only while somebody holds a share. Call {@link #liveRelease} when done.
     */
    FrameHub liveAcquire() throws IOException;

    void liveRelease();

    /** True while the picture from the camera is flowing. */
    boolean liveConnected();

    /** Number of holders of the live picture. */
    int liveClients();

    void close();
}
