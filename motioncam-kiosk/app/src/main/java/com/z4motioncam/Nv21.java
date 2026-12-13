package com.z4motioncam;

/** Turns preview frames the right way up: a video player cannot be told to rotate by the page. Pure Java. */
final class Nv21 {
    private Nv21() {
    }

    /**
     * Takes the centre {@code cw} x {@code ch} (both even) of the frame and rotates it clockwise by
     * 0, 90, 180 or 270 degrees; for 90 and 270 the result is {@code ch} wide.
     */
    static void cropRotate(byte[] src, int w, int h, int cw, int ch, int degrees, byte[] dst) {
        int left = (w - cw) / 2 & ~1;
        int top = (h - ch) / 2 & ~1;
        boolean swap = degrees == 90 || degrees == 270;
        int outW = swap ? ch : cw;
        int outH = swap ? cw : ch;
        // Brightness, one byte per pixel; then the colour pairs, one per 2 x 2 pixels.
        plane(src, top * w + left, w, 1, dst, 0, cw, ch, outW, outH, degrees);
        plane(src, w * h + top / 2 * w + left, w, 2, dst, outW * outH, cw / 2, ch / 2, outW / 2, outH / 2, degrees);
    }

    /** This runs for every pixel on an old phone: each output row is a walk with a fixed step. */
    private static void plane(byte[] src, int from, int stride, int step, byte[] dst, int to,
                              int cw, int ch, int outW, int outH, int degrees) {
        int origin; // source of the first output sample
        int across; // source step for one sample to the right in the output
        int down;   // source step for one output row
        switch (degrees) {
            case 90: origin = from + (ch - 1) * stride; across = -stride; down = step; break;
            case 180: origin = from + (ch - 1) * stride + (cw - 1) * step; across = -step; down = -stride; break;
            case 270: origin = from + (cw - 1) * step; across = stride; down = -step; break;
            default: origin = from; across = step; down = stride; break;
        }
        int d = to;
        for (int y = 0; y < outH; y++) {
            int s = origin + y * down;
            if (across == step) { // not turned: whole rows at once
                System.arraycopy(src, s, dst, d, outW * step);
                d += outW * step;
            } else if (step == 1) {
                for (int x = 0; x < outW; x++, s += across) dst[d++] = src[s];
            } else {
                for (int x = 0; x < outW; x++, s += across) {
                    dst[d++] = src[s];
                    dst[d++] = src[s + 1];
                }
            }
        }
    }
}
