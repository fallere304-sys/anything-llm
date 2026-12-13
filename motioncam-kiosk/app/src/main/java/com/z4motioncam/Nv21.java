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

    private static void plane(byte[] src, int from, int stride, int step, byte[] dst, int to,
                              int cw, int ch, int outW, int outH, int degrees) {
        for (int y = 0; y < outH; y++) {
            for (int x = 0; x < outW; x++) {
                int sx;
                int sy;
                switch (degrees) {
                    case 90: sx = y; sy = ch - 1 - x; break;
                    case 180: sx = cw - 1 - x; sy = ch - 1 - y; break;
                    case 270: sx = cw - 1 - y; sy = x; break;
                    default: sx = x; sy = y; break;
                }
                int s = from + sy * stride + sx * step;
                int d = to + (y * outW + x) * step;
                dst[d] = src[s];
                if (step == 2) dst[d + 1] = src[s + 1];
            }
        }
    }
}
