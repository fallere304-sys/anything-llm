package com.z4motioncam;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * A very small HTTP/1.0 client for the cameras (plain java.net, no redirects, one request per
 * connection). It connects to an address that the caller has already checked, so the address cannot
 * change between the check and the connection.
 */
final class RawHttp {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private RawHttp() {}

    static final class Response implements Closeable {
        final int status;
        /** Lower-case names. */
        final Map<String, String> headers;
        final InputStream body;
        private final Socket socket;

        Response(int status, Map<String, String> headers, InputStream body, Socket socket) {
            this.status = status;
            this.headers = headers;
            this.body = body;
            this.socket = socket;
        }

        long contentLength() {
            try {
                String v = headers.get("content-length");
                return v == null ? -1 : Long.parseLong(v.trim());
            } catch (NumberFormatException e) {
                return -1;
            }
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // already closed
            }
        }

        /** Reads a small text body (at most {@code limit} bytes). */
        String text(int limit) throws IOException {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = body.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > limit) throw new IOException("response too large");
            }
            return new String(bos.toByteArray(), UTF8);
        }
    }

    /**
     * Sends one request and returns the response with the body still unread.
     *
     * @param extraHeaders lines like {@code "Range: bytes=0-"}; may be null
     * @param body request body or null
     */
    static Response request(InetAddress addr, int port, String hostHeader, String method, String path, String[] extraHeaders,
                            byte[] body, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(addr, port), connectTimeoutMs);
            s.setSoTimeout(readTimeoutMs);
            s.setTcpNoDelay(true);
            StringBuilder h = new StringBuilder(method).append(' ').append(path).append(" HTTP/1.0\r\nHost: ").append(hostHeader)
                    .append("\r\nConnection: close\r\n");
            if (extraHeaders != null) {
                for (String x : extraHeaders) {
                    if (x.indexOf('\r') >= 0 || x.indexOf('\n') >= 0) throw new IOException("bad header");
                    h.append(x).append("\r\n");
                }
            }
            if (body != null) h.append("Content-Length: ").append(body.length).append("\r\n");
            h.append("\r\n");
            OutputStream out = s.getOutputStream();
            out.write(h.toString().getBytes(UTF8));
            if (body != null) out.write(body);
            out.flush();
            InputStream in = new BufferedInputStream(s.getInputStream(), 16 * 1024);
            String status = readLine(in);
            if (status == null || !status.startsWith("HTTP/")) throw new IOException("not an HTTP answer");
            String[] parts = status.split(" ", 3);
            int code;
            try {
                code = Integer.parseInt(parts[1].trim());
            } catch (RuntimeException e) {
                throw new IOException("bad status line");
            }
            Map<String, String> headers = new HashMap<>();
            for (int i = 0; i < 64; i++) {
                String line = readLine(in);
                if (line == null || line.isEmpty()) break;
                int c = line.indexOf(':');
                if (c > 0) headers.put(line.substring(0, c).trim().toLowerCase(Locale.US), line.substring(c + 1).trim());
            }
            return new Response(code, headers, in, s);
        } catch (IOException | RuntimeException e) {
            try {
                s.close();
            } catch (IOException ignored) {
                // nothing to do
            }
            throw e instanceof IOException ? (IOException) e : new IOException(e);
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        while (true) {
            int c = in.read();
            if (c < 0) return sb.length() == 0 ? null : sb.toString();
            if (c == '\n') return sb.toString();
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 4096) throw new IOException("header too long");
        }
    }
}
