package com.z4motioncam;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Bundle;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * The second, small H.264 encoder that feeds {@link LiveHls}. Only exists while somebody watches.
 * Not thread-safe: all calls must come from the camera thread.
 */
@SuppressWarnings("deprecation") // The YUV420 flexible formats are the documented ByteBuffer input on API 21.
final class LiveEncoder {
    private static final String TAG = "LiveEncoder";
    static final int FPS = 10;
    private static final int BITRATE = 700_000;

    private final int srcWidth;
    private final int srcHeight;
    private final int cropWidth;
    private final int cropHeight;
    private final int width;
    private final int height;
    private final int rotation;
    private final int colorFormat;
    private final int stride;
    private final int sliceHeight;
    /** Null when the frame needs neither turning nor cropping. */
    private final byte[] turned;
    private final byte[] converted;
    private final TimeStamper stamper;
    private final MediaCodec codec;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private byte[] config = new byte[0];
    private long lastPtsUs = -1;
    private long keyAskedUs;

    LiveEncoder(int srcWidth, int srcHeight, int rotation, boolean timestamp) throws IOException {
        this.srcWidth = srcWidth;
        this.srcHeight = srcHeight;
        this.rotation = rotation;
        // Multiples of 16: hardware encoders disagree about how other sizes are laid out.
        cropWidth = srcWidth & ~15;
        cropHeight = srcHeight & ~15;
        boolean swap = rotation == 90 || rotation == 270;
        width = swap ? cropHeight : cropWidth;
        height = swap ? cropWidth : cropHeight;
        int[] chosen = new int[1];
        String name = VideoRecorder.pickEncoder(chosen);
        colorFormat = chosen[0];
        MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat);
        format.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        MediaCodec c = MediaCodec.createByCodecName(name);
        int s;
        int sh;
        try {
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            c.start();
            MediaFormat in = c.getInputFormat();
            s = in.containsKey("stride") ? Math.max(width, in.getInteger("stride")) : width;
            sh = in.containsKey("slice-height") ? Math.max(height, in.getInteger("slice-height")) : height;
        } catch (RuntimeException e) {
            c.release();
            throw e;
        }
        codec = c;
        stride = s;
        sliceHeight = sh;
        boolean asIs = rotation == 0 && cropWidth == srcWidth && cropHeight == srcHeight;
        turned = asIs ? null : new byte[width * height * 3 / 2];
        converted = new byte[stride * sliceHeight * 3 / 2];
        stamper = timestamp ? new TimeStamper(width, height, stride, sliceHeight, colorFormat, 0) : null;
    }

    /** Queues one frame and hands whatever is finished to {@code sink}. */
    void encode(byte[] nv21, long ptsUs, long wallMs, LiveHls sink) {
        if (ptsUs <= lastPtsUs) ptsUs = lastPtsUs + 1;
        int idx = codec.dequeueInputBuffer(0);
        if (idx >= 0) {
            ByteBuffer in = codec.getInputBuffer(idx);
            if (in == null || in.capacity() < converted.length) {
                codec.queueInputBuffer(idx, 0, 0, ptsUs, 0);
            } else {
                if (turned != null) {
                    Nv21.cropRotate(nv21, srcWidth, srcHeight, cropWidth, cropHeight, rotation, turned);
                }
                VideoRecorder.convert(turned != null ? turned : nv21, converted, width, height, stride, sliceHeight, colorFormat);
                if (stamper != null) stamper.stamp(converted, wallMs, ServerClock.APP.trusted());
                // By the clock, not by frame count: fewer frames come when the phone is warm.
                if (ptsUs - keyAskedUs >= LiveHls.SEGMENT_US) {
                    keyAskedUs = ptsUs;
                    Bundle b = new Bundle();
                    b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                    codec.setParameters(b);
                }
                in.clear();
                in.put(converted, 0, converted.length);
                codec.queueInputBuffer(idx, 0, converted.length, ptsUs, 0);
                lastPtsUs = ptsUs;
            }
        }
        drain(sink);
    }

    private void drain(LiveHls sink) {
        while (true) {
            int idx = codec.dequeueOutputBuffer(info, 0);
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) return;
            if (idx < 0) continue; // format or buffer change notices
            ByteBuffer out = codec.getOutputBuffer(idx);
            if (out != null && info.size > 0) {
                byte[] data = new byte[info.size];
                out.position(info.offset);
                out.limit(info.offset + info.size);
                out.get(data);
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    config = data;
                } else {
                    boolean key = (info.flags & MediaCodec.BUFFER_FLAG_SYNC_FRAME) != 0;
                    if (key) {
                        byte[] whole = new byte[config.length + data.length];
                        System.arraycopy(config, 0, whole, 0, config.length);
                        System.arraycopy(data, 0, whole, config.length, data.length);
                        data = whole;
                    }
                    sink.add(data, key, info.presentationTimeUs);
                }
            }
            codec.releaseOutputBuffer(idx, false);
        }
    }

    void close() {
        try {
            codec.stop();
        } catch (RuntimeException e) {
            Log.w(TAG, "codec stop failed", e);
        }
        codec.release();
    }
}
