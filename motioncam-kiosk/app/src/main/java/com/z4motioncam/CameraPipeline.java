package com.z4motioncam;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.Camera;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.List;

/**
 * Camera -> (motion detection, recording, live JPEG) on one background thread.
 *
 * <p>Every preview frame is inspected, but work is rate-limited per consumer: motion analysis a
 * few times per second, encoding at the recording frame rate only while recording, and JPEG
 * compression only while somebody is watching.
 */
@SuppressWarnings("deprecation") // Camera1 is the simplest and lightest API on Android 5-7.
final class CameraPipeline implements Camera.PreviewCallback, Camera.ErrorCallback {
    private static final String TAG = "CameraPipeline";
    private static final int JPEG_QUALITY = 60;
    private static final long STORAGE_CHECK_MS = 15_000L;
    /**
     * A file is continued in a new one beyond this size even when splitting is off: Android's MP4
     * writer uses 32-bit offsets, so files must stay well below 4 GB (about 7 hours at 640x480).
     */
    static final long MAX_FILE_BYTES = 3_500_000_000L;
    private static final long REOPEN_DELAY_MS = 3_000L;
    /** Sensor rate while only watching for motion (nobody viewing, not recording). */
    private static final int IDLE_FPS = 5;
    /** Stay at the full rate this long after the last viewer / recording, to avoid flapping. */
    private static final long ACTIVE_HOLD_MS = 5_000L;
    /**
     * Some camera drivers silently stop delivering preview frames (no error callback), e.g. after
     * the screen turned off. Frames normally arrive at least 5 times a second, so this long without
     * one means the camera is stuck: it is closed and opened again.
     */
    static final long FRAME_TIMEOUT_MS = 15_000L;
    private static final long WATCHDOG_MS = 5_000L;

    /** Notable camera events for the run-time log shown in the browser. */
    interface Events {
        void event(String text);
    }

    private final Context context;
    private final AppSettings settings;
    private final RecordingStore store;
    private final FrameHub hub;
    private final Events events;
    private final HandlerThread thread;
    private final Handler handler;

    private Camera camera;
    private PreviewSink sink;
    private int width;
    private int height;
    /** Person mode: motion area (share of the grid) that opens the gate; the shape check does the rest. */
    static final float PERSON_GATE_AREA = 0.006f;
    private MotionDetector detector;
    private VideoRecorder recorder;
    private final ByteArrayOutputStream jpegBuf = new ByteArrayOutputStream(64 * 1024);
    /** Live JPEGs are made from a half-size copy for 1280-wide and larger frames. */
    private int liveScale;
    private byte[] liveFrame;
    private Rect liveRect;
    private int[] idleRange;
    private int[] activeRange;
    private int[] currentRange;
    private long lastActiveMs;

    /** Person mode only (null in motion mode): see PersonGate for the rules. */
    private PersonDetector person;
    private HybridPersonDetector hybrid;
    /** Body model of this build: "ok", "none" (light build) or "failed"; "" outside person mode. */
    private volatile String bodyModelState = "";
    private final PersonGate gate = new PersonGate();
    private final PersonDetector.Input personInput = new PersonDetector.Input();
    private volatile long lastPersonSeenMs;
    private volatile long lastPersonWallMs;
    private volatile String personBasis = "";
    private static final long PERSON_STATUS_HOLD_MS = 10_000L;

    private volatile ThermalPolicy.Level level = ThermalPolicy.Level.NORMAL;
    private volatile int batteryPct = -1;
    private long lastAnalyzeMs;
    private long lastLiveMs;
    private static final long LIVE_RETRY_MS = 60_000L;
    private LiveEncoder liveEncoder;
    private long lastVideoMs;
    private long liveRetryMs;
    private long lastEncodeMs;
    private long lastStorageCheckMs;
    private long lastFrameMs;
    private int openFailures;

    // Status, read from other threads.
    private volatile boolean running;
    private volatile boolean recording;
    private volatile long lastMotionMs;
    private volatile long lastMotionWallMs;
    private volatile float motionRatio;
    private volatile String error;
    private volatile boolean storageFull;

    CameraPipeline(Context context, AppSettings settings, RecordingStore store, FrameHub hub, Events events) {
        this.context = context.getApplicationContext();
        this.settings = settings;
        this.store = store;
        this.hub = hub;
        this.events = events;
        this.thread = new HandlerThread("camera");
        thread.start();
        this.handler = new Handler(thread.getLooper());
    }

    void start() {
        handler.post(new Runnable() {
            @Override
            public void run() {
                open();
            }
        });
        handler.postDelayed(watchdog, WATCHDOG_MS);
    }

    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (camera != null && running && SystemClock.elapsedRealtime() - lastFrameMs > FRAME_TIMEOUT_MS) {
                Log.w(TAG, "no preview frames, reopening the camera");
                events.event("カメラの映像が" + FRAME_TIMEOUT_MS / 1000 + "秒止まったため、カメラを開き直しました"
                        + (recording ? "（録画中だったファイルは保存済み）" : ""));
                close();
                open();
            }
            handler.postDelayed(this, WATCHDOG_MS);
        }
    };

    /** Stops the camera, finalizes any recording and ends the thread. Blocks briefly. */
    void shutdown() {
        handler.removeCallbacks(watchdog);
        handler.post(new Runnable() {
            @Override
            public void run() {
                close();
                thread.quit();
            }
        });
        try {
            thread.join(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Like {@link #shutdown()} but never blocks the caller: closing the camera and finishing the
     * recording can take seconds on some devices, which on the main thread ends in an "app not
     * responding" dialog. {@code done} runs on a helper thread once the pipeline thread has ended.
     */
    void shutdownAsync(final Runnable done) {
        handler.removeCallbacks(watchdog);
        handler.post(new Runnable() {
            @Override
            public void run() {
                close();
                thread.quit();
            }
        });
        Thread waiter = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    thread.join(15_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (done != null) done.run();
            }
        }, "pipeline-shutdown");
        waiter.setDaemon(true);
        waiter.start();
    }

    void setThermalLevel(ThermalPolicy.Level l) {
        level = l;
    }

    /** 0..100, or -1 when unknown. */
    void setBatteryPct(int pct) {
        batteryPct = pct;
    }

    boolean isRunning() {
        return running;
    }

    boolean isRecording() {
        return recording;
    }

    float motionRatio() {
        return motionRatio;
    }

    long lastMotionWallMs() {
        return lastMotionWallMs;
    }

    String error() {
        return error;
    }

    /** Person mode: the last check saw a person within the last few seconds. */
    boolean personPresent() {
        return person != null && lastPersonSeenMs > 0
                && SystemClock.elapsedRealtime() - lastPersonSeenMs < PERSON_STATUS_HOLD_MS;
    }

    long lastPersonWallMs() {
        return lastPersonWallMs;
    }

    String personBasis() {
        return personBasis;
    }

    /** "ok" / "none" / "failed" for the body model, "" outside person mode; "failed" also once it kept failing while running. */
    String bodyModelState() {
        HybridPersonDetector h = hybrid;
        if (h != null && "ok".equals(bodyModelState) && !h.bodyUsable()) return "failed";
        return bodyModelState;
    }

    boolean storageFull() {
        return storageFull;
    }

    // ---- camera thread only below ----

    private void open() {
        try {
            int id = findBackCamera();
            camera = Camera.open(id);
            camera.setErrorCallback(this);
            Camera.Parameters p = camera.getParameters();
            Camera.Size size = chooseSize(p.getSupportedPreviewSizes(), settings.width, settings.height);
            p.setPreviewSize(size.width, size.height);
            p.setPreviewFormat(ImageFormat.NV21);
            List<int[]> ranges = p.getSupportedPreviewFpsRange();
            activeRange = chooseFpsRange(ranges, settings.fps * 1000);
            idleRange = chooseFpsRange(ranges, Math.min(IDLE_FPS, settings.fps) * 1000);
            // Only worth switching when idle really runs the sensor slower.
            if (activeRange == null || idleRange == null || idleRange[1] >= activeRange[1]) idleRange = null;
            int[] range = idleRange != null ? idleRange : activeRange;
            if (range != null) p.setPreviewFpsRange(range[0], range[1]);
            currentRange = range;
            List<String> focus = p.getSupportedFocusModes();
            if (focus != null && focus.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
            }
            List<String> flash = p.getSupportedFlashModes();
            if (flash != null && flash.contains(Camera.Parameters.FLASH_MODE_OFF)) {
                p.setFlashMode(Camera.Parameters.FLASH_MODE_OFF);
            }
            if (p.isVideoStabilizationSupported()) p.setVideoStabilization(false);
            camera.setParameters(p);

            width = size.width;
            height = size.height;
            liveScale = width >= 1280 ? 2 : 1;
            liveFrame = liveScale == 1 ? null : new byte[(width / 2) * (height / 2) * 3 / 2];
            liveRect = new Rect(0, 0, width / liveScale, height / liveScale);
            detector = MotionDetector.forFrame(width, height);
            gate.reset();
            if (settings.personMode()) {
                AndroidBodyModel model = AndroidBodyModel.open(context);
                hybrid = new HybridPersonDetector(new AndroidFaceFinder(), model.finder(), settings.personSens);
                person = hybrid;
                bodyModelState = model.state();
                if ("failed".equals(model.state())) events.event("体のモデルを読み込めませんでした（顔と形だけで人を判定します）");
            } else {
                person = null;
                hybrid = null;
                bodyModelState = "";
            }
            recorder = new VideoRecorder(width, height, settings.bitrate(), settings.fps, settings.rotation,
                    settings.timestamp);

            sink = new PreviewSink(handler);
            camera.setPreviewTexture(sink.texture());
            int frameBytes = width * height * ImageFormat.getBitsPerPixel(ImageFormat.NV21) / 8;
            for (int i = 0; i < 3; i++) camera.addCallbackBuffer(new byte[frameBytes]);
            camera.setPreviewCallbackWithBuffer(this);
            camera.startPreview();
            lastFrameMs = SystemClock.elapsedRealtime();
            running = true;
            error = null;
            if (openFailures > 0) events.event("カメラを再び開けました（" + (openFailures + 1) + "回目で成功）");
            openFailures = 0;
            Log.i(TAG, "camera started " + width + "x" + height + " fps=" + (range == null ? "?" : range[1])
                    + (idleRange != null ? " (idle " + idleRange[1] + ", active " + activeRange[1] + ")" : ""));
        } catch (Exception e) {
            Log.e(TAG, "camera open failed", e);
            error = "カメラを開けません: " + e.getMessage();
            // Only the first failure of a series: retries follow every few seconds.
            if (openFailures++ == 0) events.event("カメラを開けません（ほかのアプリが使用中、または端末の制限）: " + e.getMessage());
            close();
            scheduleReopen();
        }
    }

    private void close() {
        stopRecording();
        closeLive();
        if (person != null) {
            person.close();
            person = null;
            hybrid = null;
        }
        if (camera != null) {
            try {
                camera.setPreviewCallbackWithBuffer(null);
                camera.stopPreview();
            } catch (RuntimeException ignored) {
                // camera already dead
            }
            camera.release();
            camera = null;
        }
        if (sink != null) {
            sink.release();
            sink = null;
        }
        running = false;
        hub.hls.setAvailable(false); // nobody waits for a video that cannot come
        hub.clear();
    }

    private void scheduleReopen() {
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (camera == null) open();
            }
        }, REOPEN_DELAY_MS);
    }

    @Override
    public void onError(int err, Camera cam) {
        Log.e(TAG, "camera error " + err);
        error = "カメラエラー (" + err + ")、再接続中";
        events.event(err == 2 ? "ほかのアプリがカメラを使ったため切断されました（自動で再接続）"
                : "カメラエラー（" + err + "）のため再接続します");
        close();
        scheduleReopen();
    }

    @Override
    public void onPreviewFrame(byte[] data, Camera cam) {
        if (data == null) return;
        lastFrameMs = SystemClock.elapsedRealtime();
        try {
            processFrame(data, SystemClock.elapsedRealtime());
        } catch (RuntimeException e) {
            Log.e(TAG, "frame processing failed", e);
            error = "処理エラー: " + e.getMessage();
            dropLive(SystemClock.elapsedRealtime()); // a second encoder may be what broke it
            stopRecording();
        } finally {
            if (camera != null) camera.addCallbackBuffer(data);
        }
    }

    private void processFrame(byte[] frame, long now) {
        ThermalPolicy.Level l = level;

        if (now - lastAnalyzeMs >= ThermalPolicy.analyzeIntervalMs(l)) {
            lastAnalyzeMs = now;
            // Person mode looks at the shape afterwards, so its gate may be as sensitive as it gets.
            float area = settings.motionAreaThreshold();
            if (person != null) area = Math.min(area, PERSON_GATE_AREA);
            boolean motion = detector.update(frame, width, height, area);
            motionRatio = detector.lastRatio();
            if (person != null) {
                person.observeMotion(detector.changedMask(), detector.gridW(), detector.gridH(), settings.rotation, now);
            }
            if (motion) {
                lastMotionMs = now;
                lastMotionWallMs = ServerClock.APP.now();
                if (person != null) gate.onMotion(now); // person mode: motion only opens the gate
                else if (!recorder.isRecording()) startRecording(now);
            }
        }
        if (person != null) checkPerson(frame, now, l);

        if (recorder.isRecording()) {
            long keepMs = settings.postRecordSec * 1000L;
            boolean idle = person != null ? gate.shouldStop(now, keepMs) : now - lastMotionMs > keepMs;
            if (idle) {
                if (person != null) events.event("人が見えなくなって" + settings.postRecordSec + "秒たったため、録画を止めました");
                stopRecording();
            } else {
                boolean timeUp = settings.segmentMin > 0 && now - recorder.startedAtMs() > settings.segmentMin * 60_000L;
                if (timeUp) {
                    stopRecording();
                    startRecording(now);
                } else if (now - lastStorageCheckMs > STORAGE_CHECK_MS) {
                    lastStorageCheckMs = now;
                    if (!store.ensureFreeSpace()) {
                        storageFull = true;
                        stopRecording();
                    } else if (recorder.partFile() != null && recorder.partFile().length() > MAX_FILE_BYTES) {
                        stopRecording();
                        startRecording(now);
                    }
                }
                long frameInterval = 1000L / ThermalPolicy.recordFps(l, settings.fps);
                // Small tolerance so camera timing jitter does not halve the frame rate.
                if (recorder.isRecording() && now - lastEncodeMs >= frameInterval - 15) {
                    lastEncodeMs = now;
                    recorder.encode(frame, (now - recorder.startedAtMs()) * 1000L, ServerClock.APP.now());
                }
            }
        }

        boolean affordable = LiveHls.mayEncode(l, batteryPct);
        hub.hls.setAvailable(affordable);
        if (affordable && hub.hls.isWanted()) feedLive(frame, now, l);
        else closeLive();

        boolean wanted = hub.isWanted(System.currentTimeMillis());
        if (wanted && now - lastLiveMs >= ThermalPolicy.liveIntervalMs(l)) {
            lastLiveMs = now;
            jpegBuf.reset();
            byte[] src = frame;
            if (liveScale == 2) {
                downscale2x(frame, width, height, liveFrame);
                src = liveFrame;
            }
            new YuvImage(src, ImageFormat.NV21, liveRect.width(), liveRect.height(), null)
                    .compressToJpeg(liveRect, JPEG_QUALITY, jpegBuf);
            hub.publish(jpegBuf.toByteArray());
        }

        // The video needs no more frames than the idle rate delivers, so it does not speed the sensor up.
        updateSensorRate(wanted || recorder.isRecording(), l, now);
    }

    /** Encodes the live picture as video while a player asks for it. */
    private void feedLive(byte[] frame, long now, ThermalPolicy.Level l) {
        long interval = Math.max(1000L / LiveEncoder.FPS, ThermalPolicy.liveIntervalMs(l));
        if (now - lastVideoMs < interval - 15 || now < liveRetryMs) return;
        lastVideoMs = now;
        try {
            if (liveEncoder == null) {
                liveEncoder = new LiveEncoder(liveRect.width(), liveRect.height(), settings.rotation,
                        settings.timestamp);
            }
            byte[] src = frame;
            if (liveScale == 2) {
                downscale2x(frame, width, height, liveFrame);
                src = liveFrame;
            }
            liveEncoder.encode(src, now * 1000L, ServerClock.APP.now(), hub.hls);
        } catch (IOException | RuntimeException e) {
            // Only this view is lost: detection and recording go on.
            Log.w(TAG, "live video failed", e);
            dropLive(now);
            liveRetryMs = now + LIVE_RETRY_MS; // also when the encoder could not even be made
            events.event("小窓用のライブ映像を作れませんでした（録画と検知は続きます）");
        }
    }

    private void closeLive() {
        if (liveEncoder != null) {
            liveEncoder.close();
            liveEncoder = null;
            hub.hls.reset(); // free the memory, and never show these pictures to a later viewer as live
        }
    }

    /** After a failure: no new second encoder for a while. */
    private void dropLive(long now) {
        if (liveEncoder == null) return;
        closeLive();
        liveRetryMs = now + LIVE_RETRY_MS;
    }

    /**
     * Person mode: asks the detector (only while motion is recent, or every few seconds while
     * recording) and lets {@link PersonGate} decide when to start.
     */
    private void checkPerson(byte[] frame, long now, ThermalPolicy.Level l) {
        if (!gate.wantCheck(now, recorder.isRecording(), l)) return;
        PersonDetector.Input in = personInput;
        in.nowMs = now;
        in.nv21 = frame;
        in.width = width;
        in.height = height;
        in.rotation = settings.rotation;
        in.motionMask = detector.changedMask();
        in.gridW = detector.gridW();
        in.gridH = detector.gridH();
        in.recording = recorder.isRecording();
        in.thermal = l;
        PersonDetector.Result r = person.detect(in);
        in.nv21 = null;
        if (r == PersonDetector.Result.SKIPPED) return; // the body model is rate-limited: not a check
        gate.onResult(now, r.person, recorder.isRecording());
        if (r.person) {
            lastPersonSeenMs = now;
            lastPersonWallMs = ServerClock.APP.now();
            personBasis = r.basis;
        }
        if (!recorder.isRecording() && gate.shouldStart(now)) {
            startRecording(now);
            if (recorder.isRecording()) {
                gate.onRecordingStarted(now);
                events.event("人を検知したため録画を開始しました（根拠: " + r.basis + "）");
            }
        }
    }

    /**
     * Runs the sensor at the low idle rate while it only watches for motion, and at the configured
     * rate while recording or while someone is watching. When hot, it stays at the idle rate.
     */
    private void updateSensorRate(boolean busy, ThermalPolicy.Level l, long now) {
        if (idleRange == null) return;
        if (busy) lastActiveMs = now;
        boolean hot = l.ordinal() >= ThermalPolicy.Level.HOT.ordinal();
        int[] want = !hot && now - lastActiveMs < ACTIVE_HOLD_MS ? activeRange : idleRange;
        if (want == currentRange) return;
        try {
            Camera.Parameters p = camera.getParameters();
            p.setPreviewFpsRange(want[0], want[1]);
            camera.setParameters(p);
            currentRange = want;
        } catch (RuntimeException e) {
            // Some camera drivers refuse changing the rate during preview: keep one fixed rate.
            Log.w(TAG, "fps switch not supported", e);
            idleRange = null;
        }
    }

    /** Nearest-neighbour 2x downscale of an NV21 frame (even dimensions). */
    static void downscale2x(byte[] src, int w, int h, byte[] dst) {
        int w2 = w / 2;
        int h2 = h / 2;
        for (int y = 0; y < h2; y++) {
            int s = 2 * y * w;
            int d = y * w2;
            for (int x = 0; x < w2; x++) dst[d + x] = src[s + 2 * x];
        }
        int srcUv = w * h;
        int dstUv = w2 * h2;
        for (int r = 0; r < h2 / 2; r++) {
            int s = srcUv + 2 * r * w;
            int d = dstUv + r * w2;
            for (int c = 0; c < w2; c += 2) {
                dst[d + c] = src[s + 2 * c];         // V
                dst[d + c + 1] = src[s + 2 * c + 1]; // U
            }
        }
    }

    private void startRecording(long now) {
        lastStorageCheckMs = now;
        if (!store.ensureFreeSpace()) {
            storageFull = true;
            error = "空き容量不足のため録画できません";
            return;
        }
        storageFull = false;
        try {
            File part = store.newPartFile(ServerClock.APP.now());
            try {
                recorder.start(part, now);
            } catch (IOException | RuntimeException e) {
                if (liveEncoder == null) throw e;
                // A phone may only have room for one encoder: the recording comes first.
                dropLive(now);
                part = store.newPartFile(ServerClock.APP.now());
                recorder.start(part, now);
            }
            lastEncodeMs = 0;
            recording = true;
            Log.i(TAG, "recording " + part.getName());
        } catch (Exception e) {
            Log.e(TAG, "recorder start failed", e);
            error = "録画を開始できません: " + e.getMessage();
        }
    }

    private void stopRecording() {
        if (recorder != null && recorder.isRecording()) {
            // When it began, by the clock as it is now (the server may have answered meanwhile).
            long startMs = ServerClock.APP.now() - (SystemClock.elapsedRealtime() - recorder.startedAtMs());
            File f = store.finished(recorder.stop(), startMs, ServerClock.APP.trusted());
            Log.i(TAG, "recording finished " + (f == null ? "(empty)" : f.getName()));
            if (f != null && !f.setLastModified(ServerClock.APP.now())) Log.w(TAG, "cannot set the file time");
            store.requestThumb(f); // thumbnail for the recordings list, made in the background
        }
        recording = false;
    }

    private static int findBackCamera() {
        Camera.CameraInfo info = new Camera.CameraInfo();
        for (int i = 0; i < Camera.getNumberOfCameras(); i++) {
            Camera.getCameraInfo(i, info);
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) return i;
        }
        return 0;
    }

    /** Exact match if available, otherwise the supported size closest in pixel count. */
    private static Camera.Size chooseSize(List<Camera.Size> sizes, int w, int h) {
        Camera.Size best = sizes.get(0);
        long bestDiff = Long.MAX_VALUE;
        for (Camera.Size s : sizes) {
            if (s.width == w && s.height == h) return s;
            // Fallbacks stay on 16-aligned, even sizes: avoids encoder padding quirks.
            if (s.width % 16 != 0 || s.height % 16 != 0) continue;
            long diff = Math.abs((long) s.width * s.height - (long) w * h);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        return best;
    }

    /**
     * The range with the smallest maximum that still reaches the target (the sensor then runs no
     * faster than needed), preferring the lowest minimum so auto exposure can use long shutter
     * times in a dark nursery. If nothing reaches the target, the fastest range.
     */
    static int[] chooseFpsRange(List<int[]> ranges, int targetMilliFps) {
        if (ranges == null || ranges.isEmpty()) return null;
        int[] best = null;
        int[] fastest = null;
        for (int[] r : ranges) {
            if (fastest == null || r[1] > fastest[1]) fastest = r;
            if (r[1] < targetMilliFps) continue;
            if (best == null || r[1] < best[1] || (r[1] == best[1] && r[0] < best[0])) best = r;
        }
        return best != null ? best : fastest;
    }
}
