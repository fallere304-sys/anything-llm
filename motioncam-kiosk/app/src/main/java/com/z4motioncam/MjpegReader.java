package com.z4motioncam;

import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

/**
 * Reads the JPEG frames out of a {@code multipart/x-mixed-replace} stream as the camera sends it
 * ({@code --frame}, part headers with Content-Length, the JPEG, CRLF).
 */
final class MjpegReader {
    static final int MAX_FRAME = 4 * 1024 * 1024;
    private final InputStream in;

    MjpegReader(InputStream in) {
        this.in = in;
    }

    /** The next JPEG, or null at the end of the stream. */
    byte[] next() throws IOException {
        long length = -1;
        boolean inHeaders = false;
        for (int guard = 0; guard < 200; guard++) {
            String line = readLine();
            if (line == null) return null;
            if (!inHeaders) {
                if (line.startsWith("--")) inHeaders = true; // boundary line
                continue;
            }
            if (line.isEmpty()) {
                if (length < 0) {
                    inHeaders = false; // part without a length: skip to the next boundary
                    continue;
                }
                if (length == 0 || length > MAX_FRAME) throw new IOException("bad frame length " + length);
                byte[] data = new byte[(int) length];
                int off = 0;
                while (off < data.length) {
                    int n = in.read(data, off, data.length - off);
                    if (n < 0) return null;
                    off += n;
                }
                return data;
            }
            String l = line.toLowerCase(Locale.US);
            if (l.startsWith("content-length:")) {
                try {
                    length = Long.parseLong(l.substring("content-length:".length()).trim());
                    if (length < 0) throw new IOException("bad Content-Length");
                } catch (NumberFormatException e) {
                    throw new IOException("bad Content-Length");
                }
            }
        }
        throw new IOException("no frame");
    }

    private String readLine() throws IOException {
        StringBuilder sb = new StringBuilder();
        while (true) {
            int c = in.read();
            if (c < 0) return sb.length() == 0 ? null : sb.toString();
            if (c == '\n') return sb.toString();
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 1024) throw new IOException("line too long");
        }
    }
}
